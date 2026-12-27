@file:Suppress("TooManyFunctions") // one page: section composables, small rows and its dialogs

package com.bydmate.app.ui.settings

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.COORD_PRECISION_EXACT
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.MemoryFact
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.NameHint
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.ports.keepsSlotCoordinates
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import com.bydmate.app.assistant.services.MemoryService
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.components.BydPrimaryButton
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.theme.BydTheme

/** Place dialog target: the fixed Home/Work slot, or an extra place (a null slot adds a new one). */
private sealed interface MemoryPlaceTarget {
    data class Fixed(val label: String, val slot: PlaceSlot?) : MemoryPlaceTarget

    data class Extra(val slot: PlaceSlot?) : MemoryPlaceTarget
}

/** Fact dialog target: adding a new fact or editing [fact]. */
private sealed interface MemoryFactTarget {
    data object Add : MemoryFactTarget

    data class Edit(val fact: MemoryFact) : MemoryFactTarget
}

/** Name dialog target: adding a new name or editing [hint]. */
private sealed interface MemoryNameTarget {
    data object Add : MemoryNameTarget

    data class Edit(val hint: NameHint) : MemoryNameTarget
}

/**
 * Settings → Assistant → Memory page (MemoryStore v3, Section 4.12). Stateless: every value comes
 * from [state] and every change goes through [viewModel] callbacks (PAT-001).
 */
@Composable
internal fun AssistantMemoryPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    val memory = state.memory
    var limitDialogVisible by remember { mutableStateOf(false) }
    var factTarget by remember { mutableStateOf<MemoryFactTarget?>(null) }
    var comfortPreference by remember { mutableStateOf<ComfortPreference?>(null) }
    var nameTarget by remember { mutableStateOf<MemoryNameTarget?>(null) }
    var placeTarget by remember { mutableStateOf<MemoryPlaceTarget?>(null) }
    var forgetAllDialogVisible by remember { mutableStateOf(false) }

    // The agent changes memory while Settings is closed; reload it on entry.
    LaunchedEffect(Unit) { viewModel.refreshMemory() }

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_agent_memory_title))
    SettingHint(stringResource(R.string.settings_agent_memory_hint))
    if (!memory.hasContent) {
        SettingHint(stringResource(R.string.settings_agent_memory_empty))
    }

    MemoryCard {
        SettingToggleRow(
            title = stringResource(R.string.settings_assistant_memory_proactive_title),
            description = stringResource(R.string.settings_assistant_memory_proactive_hint),
            checked = memory.proactive,
            onCheckedChange = { viewModel.setMemoryProactive(it) },
            traceId = "memory_proactive",
        )
        SettingDivider()
        SettingValueRow(
            title = stringResource(R.string.settings_agent_memory_limit_title),
            description = stringResource(R.string.settings_agent_memory_limit_hint),
            value = memory.maxFacts.toString(),
            onClick = { limitDialogVisible = true },
        )
    }

    SettingSubhead(stringResource(R.string.settings_assistant_memory_places_title))
    MemoryCard {
        val homeSlot = memory.placeSlot(MemoryStore.LABEL_HOME)
        PlaceSlotRow(
            title = stringResource(R.string.settings_assistant_memory_place_home),
            slot = homeSlot,
            onEdit = { placeTarget = MemoryPlaceTarget.Fixed(MemoryStore.LABEL_HOME, homeSlot) },
            onClear = { viewModel.clearMemoryPlace(MemoryStore.LABEL_HOME) },
        )
        SettingDivider()
        val workSlot = memory.placeSlot(MemoryStore.LABEL_WORK)
        PlaceSlotRow(
            title = stringResource(R.string.settings_assistant_memory_place_work),
            slot = workSlot,
            onEdit = { placeTarget = MemoryPlaceTarget.Fixed(MemoryStore.LABEL_WORK, workSlot) },
            onClear = { viewModel.clearMemoryPlace(MemoryStore.LABEL_WORK) },
        )
        SettingDivider()
        SettingActionRow(
            title = stringResource(R.string.settings_assistant_memory_other_places),
            description = stringResource(R.string.settings_assistant_memory_other_places_hint),
            buttonLabel = stringResource(R.string.settings_agent_memory_add),
            onClick = { placeTarget = MemoryPlaceTarget.Extra(slot = null) },
        )
        memory.extraPlaces().forEach { slot ->
            SettingDivider()
            PlaceSlotRow(
                title = slot.label.replaceFirstChar { it.titlecase() },
                slot = slot,
                onEdit = { placeTarget = MemoryPlaceTarget.Extra(slot) },
                onClear = { viewModel.clearMemoryPlace(slot.label) },
            )
        }
    }

    SettingSubhead(stringResource(R.string.settings_assistant_memory_comfort_title))
    MemoryCard {
        SettingHint(stringResource(R.string.settings_assistant_memory_comfort_hint))
        ComfortPreference.entries.forEachIndexed { index, preference ->
            if (index > 0) SettingDivider()
            val value = memory.comfort[preference]
            SettingActionRow(
                title = stringResource(comfortLabelRes(preference)),
                description = value ?: stringResource(R.string.settings_assistant_memory_not_set),
                buttonLabel = stringResource(
                    if (value != null) R.string.settings_agent_memory_edit
                    else R.string.settings_assistant_memory_set,
                ),
                onClick = { comfortPreference = preference },
                secondButtonLabel = stringResource(R.string.settings_assistant_memory_clear),
                onSecondClick = { viewModel.clearMemoryComfort(preference) },
                secondButtonEnabled = value != null,
            )
        }
    }

    SettingSubhead(stringResource(R.string.settings_assistant_memory_names_title))
    MemoryCard {
        SettingActionRow(
            title = stringResource(R.string.settings_assistant_memory_name_add_title),
            description = stringResource(R.string.settings_assistant_memory_names_hint),
            buttonLabel = stringResource(R.string.settings_agent_memory_add),
            onClick = { nameTarget = MemoryNameTarget.Add },
        )
        memory.names.forEach { hint ->
            SettingDivider()
            SettingActionRow(
                title = hint.name,
                description = hint.heard.takeIf { it.isNotEmpty() }?.let {
                    stringResource(R.string.settings_assistant_memory_name_heard, it.joinToString(", "))
                },
                buttonLabel = stringResource(R.string.settings_agent_memory_edit),
                onClick = { nameTarget = MemoryNameTarget.Edit(hint) },
                secondButtonLabel = stringResource(R.string.settings_agent_memory_forget_one),
                onSecondClick = { viewModel.deleteMemoryFact(hint.id) },
            )
        }
    }

    SettingSubhead(stringResource(R.string.settings_assistant_memory_facts_title))
    MemoryCard {
        SettingActionRow(
            title = stringResource(R.string.settings_agent_memory_add_title),
            description = stringResource(
                R.string.settings_assistant_memory_fact_count,
                memory.facts.size,
                memory.maxFacts,
            ),
            buttonLabel = stringResource(R.string.settings_agent_memory_add),
            onClick = { factTarget = MemoryFactTarget.Add },
        )
        memory.facts.forEach { fact ->
            SettingDivider()
            FactRow(
                fact = fact,
                onEdit = { factTarget = MemoryFactTarget.Edit(fact) },
                onDelete = { viewModel.deleteMemoryFact(fact.id) },
            )
        }
    }

    MemoryCard {
        SettingActionRow(
            title = stringResource(R.string.settings_agent_memory_forget_all),
            description = stringResource(R.string.settings_assistant_memory_forget_all_hint),
            buttonLabel = stringResource(R.string.settings_agent_memory_forget_all),
            onClick = { forgetAllDialogVisible = true },
            style = SettingButtonStyle.Warning,
        )
    }

    if (limitDialogVisible) {
        MemoryLimitDialog(
            currentLimit = memory.maxFacts,
            currentFacts = memory.facts.size,
            onDismiss = { limitDialogVisible = false },
            viewModel = viewModel,
        )
    }
    factTarget?.let { target ->
        MemoryFactDialog(
            target = target,
            maxFacts = memory.maxFacts,
            factsCount = memory.facts.size,
            onDismiss = { factTarget = null },
            viewModel = viewModel,
        )
    }
    nameTarget?.let { target ->
        MemoryNameDialog(
            target = target,
            contacts = memory.nameContacts,
            onDismiss = { nameTarget = null },
            viewModel = viewModel,
        )
    }
    comfortPreference?.let { preference ->
        MemoryComfortDialog(
            preference = preference,
            currentValue = memory.comfort[preference],
            onDismiss = { comfortPreference = null },
            viewModel = viewModel,
        )
    }
    placeTarget?.let { target ->
        MemoryPlaceDialog(
            target = target,
            state = state,
            onDismiss = { placeTarget = null },
            viewModel = viewModel,
        )
    }
    if (forgetAllDialogVisible) {
        MemoryForgetAllDialog(
            onDismiss = { forgetAllDialogVisible = false },
            onConfirm = {
                viewModel.forgetAllMemory()
                forgetAllDialogVisible = false
            },
        )
    }
}

/** Elevated card that groups the rows of one Memory page section. */
@Composable
private fun MemoryCard(content: @Composable ColumnScope.() -> Unit) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

/** Extra place slots: everything except the fixed Home and Work rows. */
private fun MemoryUiState.extraPlaces(): List<PlaceSlot> =
    places.filter { it.label != MemoryStore.LABEL_HOME && it.label != MemoryStore.LABEL_WORK }

/** One place row: address or coordinate summary, edit/set and clear actions. */
@Composable
private fun PlaceSlotRow(
    title: String,
    slot: PlaceSlot?,
    onEdit: () -> Unit,
    onClear: () -> Unit,
) {
    val description = when {
        slot == null -> stringResource(R.string.settings_assistant_memory_not_set)
        !slot.address.isNullOrBlank() -> slot.address
        slot.hasCoordinates -> stringResource(
            R.string.settings_assistant_memory_coordinates,
            slot.lat ?: 0.0,
            slot.lon ?: 0.0,
        )
        else -> stringResource(R.string.settings_assistant_memory_not_set)
    }
    SettingActionRow(
        title = title,
        description = description,
        buttonLabel = stringResource(
            if (slot != null) R.string.settings_agent_memory_edit
            else R.string.settings_assistant_memory_set,
        ),
        onClick = onEdit,
        secondButtonLabel = stringResource(R.string.settings_assistant_memory_clear),
        onSecondClick = onClear,
        secondButtonEnabled = slot != null,
    )
}

/** One remembered fact: topic pill, text, provenance and edit/forget actions. */
@Composable
private fun FactRow(fact: MemoryFact, onEdit: () -> Unit, onDelete: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TopicPill(topic = fact.topic)
        SettingActionRow(
            title = fact.text,
            description = factSourceText(fact),
            buttonLabel = stringResource(R.string.settings_agent_memory_edit),
            onClick = onEdit,
            secondButtonLabel = stringResource(R.string.settings_agent_memory_forget_one),
            onSecondClick = onDelete,
        )
    }
}

/** Read-only topic label of a fact. */
@Composable
private fun TopicPill(topic: MemoryTopic) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.navyMid,
        border = BorderStroke(1.dp, colors.cardBorder),
    ) {
        Text(
            text = stringResource(topicLabelRes(topic)),
            color = colors.textSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/**
 * Provenance line of a fact: the driver's utterance prefixed with "You said: ", or the fixed
 * labels for facts added in Settings and facts migrated from the old memory. Null when the fact
 * carries no source.
 */
@Composable
private fun factSourceText(fact: MemoryFact): String? = when {
    fact.source.isBlank() -> null
    fact.source == MemoryService.SOURCE_FROM_SETTINGS ->
        stringResource(R.string.settings_assistant_memory_source_settings)
    fact.source == MemoryStore.SOURCE_MIGRATED ->
        stringResource(R.string.settings_assistant_memory_source_migrated)
    else -> stringResource(R.string.settings_assistant_memory_you_said, fact.source)
}

/** Limits `agent_memory_max_facts`: accepts 5–50, a lower limit keeps the facts already stored. */
@Composable
private fun MemoryLimitDialog(
    currentLimit: Int,
    currentFacts: Int,
    onDismiss: () -> Unit,
    viewModel: SettingsViewModel,
) {
    val context = LocalContext.current
    var value by remember { mutableStateOf(currentLimit.toString()) }
    val rangeMessage = stringResource(
        R.string.settings_agent_memory_limit_error_range,
        AssistantSettings.MIN_MEMORY_MAX_FACTS,
        AssistantSettings.MAX_MEMORY_MAX_FACTS,
    )
    val rangeHint = stringResource(
        R.string.settings_agent_memory_limit_range,
        AssistantSettings.MIN_MEMORY_MAX_FACTS,
        AssistantSettings.MAX_MEMORY_MAX_FACTS,
    )

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            BydModalHeader(
                title = stringResource(R.string.settings_agent_memory_limit_title),
                onClose = onDismiss,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsTextField(
                    label = stringResource(R.string.settings_agent_memory_limit_field_label),
                    value = value,
                    onValueChange = { value = it.filter(Char::isDigit) },
                    keyboardType = KeyboardType.Number,
                )
                SettingHint(rangeHint)
            }
        },
        confirmButton = {
            BydPrimaryButton(
                text = stringResource(R.string.settings_agent_memory_save),
                enabled = value.trim().isNotEmpty(),
                onClick = {
                    val parsed = value.trim().toIntOrNull()
                    if (parsed == null || !viewModel.setMemoryMaxFacts(parsed)) {
                        Toast.makeText(context, rangeMessage, Toast.LENGTH_SHORT).show()
                    } else {
                        if (parsed < currentFacts) {
                            Toast.makeText(
                                context,
                                context.getString(
                                    R.string.settings_agent_memory_limit_error_too_low,
                                    parsed,
                                    currentFacts,
                                ),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        onDismiss()
                    }
                },
            )
        },
    )
}

/**
 * Adds a fact or edits [MemoryFactTarget.Edit] with a topic chip; errors stay inline in the
 * dialog. A [RememberOutcome.MemoryFull] refusal shows the fact-limit message only when adding
 * reaches the fact limit ([factsCount] >= [maxFacts]); a block-budget refusal shows the generic
 * memory-full message, which does not name a count limit that is not the cause.
 */
@Composable
private fun MemoryFactDialog(
    target: MemoryFactTarget,
    maxFacts: Int,
    factsCount: Int,
    onDismiss: () -> Unit,
    viewModel: SettingsViewModel,
) {
    val colors = BydTheme.colors
    val editing = target as? MemoryFactTarget.Edit
    var text by remember(target) { mutableStateOf(editing?.fact?.text.orEmpty()) }
    var topic by remember(target) { mutableStateOf(editing?.fact?.topic ?: MemoryTopic.OTHER) }
    var error by remember(target) { mutableStateOf<String?>(null) }
    val duplicateMessage = stringResource(R.string.settings_assistant_memory_fact_duplicate)
    val factLimitMessage = stringResource(R.string.settings_assistant_memory_fact_full, maxFacts)
    val blockFullMessage = stringResource(R.string.settings_assistant_memory_full)
    val failedMessage = stringResource(R.string.settings_assistant_memory_fact_failed)
    val topicOptions = MemoryTopic.entries.map { stringResource(topicLabelRes(it)) }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            BydModalHeader(
                title = stringResource(
                    if (editing == null) R.string.settings_agent_memory_add_title
                    else R.string.settings_agent_memory_edit_title,
                ),
                onClose = onDismiss,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsTextField(
                    label = stringResource(R.string.settings_agent_memory_field_label),
                    value = text,
                    onValueChange = { newValue ->
                        text = newValue.take(MemoryStore.MAX_TEXT_CHARS)
                        error = null
                    },
                    keyboardType = KeyboardType.Text,
                    singleLine = false,
                )
                SettingChipRow(
                    title = stringResource(R.string.settings_assistant_memory_topic_label),
                    options = topicOptions,
                    selectedIndex = topic.ordinal,
                    onSelect = {
                        topic = MemoryTopic.entries[it]
                        error = null
                    },
                )
                error?.let {
                    Text(it, color = colors.socRed, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        },
        confirmButton = {
            BydPrimaryButton(
                text = stringResource(R.string.settings_agent_memory_save),
                enabled = text.isNotBlank(),
                onClick = {
                    val trimmed = text.trim()
                    val outcome = if (editing == null) {
                        viewModel.addMemoryFact(trimmed, topic)
                    } else {
                        viewModel.updateMemoryFact(editing.fact.id, trimmed, topic)
                    }
                    when (outcome) {
                        is RememberOutcome.Saved, is RememberOutcome.Updated -> onDismiss()
                        RememberOutcome.Duplicate -> error = duplicateMessage
                        is RememberOutcome.MemoryFull -> error = if (editing == null && factsCount >= maxFacts) {
                            factLimitMessage
                        } else {
                            blockFullMessage
                        }
                        is RememberOutcome.Failure -> error = failedMessage
                    }
                },
            )
        },
        dismissButton = editing?.let { edit ->
            {
                BydSecondaryButton(
                    text = stringResource(R.string.settings_agent_memory_forget_one),
                    onClick = {
                        viewModel.deleteMemoryFact(edit.fact.id)
                        onDismiss()
                    },
                )
            }
        },
    )
}

/**
 * Adds or edits a name speech recognition gets wrong. The name is typed or picked from the contacts
 * found for the typed text; misheard forms are entered separated by commas.
 */
@Composable
private fun MemoryNameDialog(
    target: MemoryNameTarget,
    contacts: NameContactsState,
    onDismiss: () -> Unit,
    viewModel: SettingsViewModel,
) {
    val colors = BydTheme.colors
    val editing = (target as? MemoryNameTarget.Edit)?.hint
    var name by remember(target) { mutableStateOf(editing?.name.orEmpty()) }
    var heard by remember(target) { mutableStateOf(editing?.heard.orEmpty().joinToString(", ")) }
    var error by remember(target) { mutableStateOf<String?>(null) }
    val duplicateMessage = stringResource(R.string.settings_assistant_memory_name_duplicate)
    val fullMessage = stringResource(R.string.settings_assistant_memory_name_full)
    val failedMessage = stringResource(R.string.settings_assistant_memory_name_failed)

    DisposableEffect(Unit) { onDispose { viewModel.clearNameContacts() } }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            BydModalHeader(
                title = stringResource(
                    if (editing == null) R.string.settings_assistant_memory_name_add_title
                    else R.string.settings_assistant_memory_name_edit_title,
                ),
                onClose = onDismiss,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SettingsTextField(
                    label = stringResource(R.string.settings_assistant_memory_name_field),
                    value = name,
                    onValueChange = {
                        name = it.take(MemoryStore.MAX_NAME_CHARS)
                        error = null
                        if (contacts != NameContactsState.Idle) viewModel.clearNameContacts()
                    },
                    keyboardType = KeyboardType.Text,
                )
                BydSecondaryButton(
                    text = stringResource(R.string.settings_assistant_memory_name_find_contact),
                    onClick = { viewModel.searchNameContacts(name) },
                    enabled = name.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                )
                NameContactResults(
                    contacts = contacts,
                    onPick = {
                        name = it.take(MemoryStore.MAX_NAME_CHARS)
                        error = null
                        viewModel.clearNameContacts()
                    },
                )
                SettingsTextField(
                    label = stringResource(R.string.settings_assistant_memory_name_heard_field),
                    value = heard,
                    onValueChange = {
                        heard = it
                        error = null
                    },
                    keyboardType = KeyboardType.Text,
                )
                SettingHint(
                    stringResource(R.string.settings_assistant_memory_name_heard_hint, MemoryStore.MAX_HEARD_FORMS),
                )
                error?.let {
                    Text(it, color = colors.socRed, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        },
        confirmButton = {
            BydPrimaryButton(
                text = stringResource(R.string.settings_agent_memory_save),
                enabled = name.isNotBlank(),
                onClick = {
                    when (viewModel.saveMemoryName(editing?.id, name, heard.split(","))) {
                        is RememberOutcome.Saved, is RememberOutcome.Updated -> onDismiss()
                        RememberOutcome.Duplicate -> error = duplicateMessage
                        is RememberOutcome.MemoryFull -> error = fullMessage
                        is RememberOutcome.Failure -> error = failedMessage
                    }
                },
            )
        },
        dismissButton = {
            BydSecondaryButton(
                text = stringResource(R.string.settings_cancel_button),
                onClick = onDismiss,
            )
        },
    )
}

/** Progress and matches of the name dialog's contact lookup. */
@Composable
private fun NameContactResults(contacts: NameContactsState, onPick: (String) -> Unit) {
    when (contacts) {
        NameContactsState.Idle -> Unit
        NameContactsState.Searching ->
            SettingHint(stringResource(R.string.settings_assistant_memory_place_searching))
        NameContactsState.Unavailable ->
            SettingHint(stringResource(R.string.settings_assistant_memory_name_contacts_unavailable))
        is NameContactsState.Found -> if (contacts.names.isEmpty()) {
            SettingHint(stringResource(R.string.settings_assistant_memory_name_no_contacts))
        } else {
            contacts.names.forEach { contact ->
                BydSecondaryButton(
                    text = contact,
                    onClick = { onPick(contact) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * Edits one comfort preference value read by the offline voice commands. A memory-full refusal
 * keeps the dialog open with that message; other outcomes dismiss it.
 */
@Composable
private fun MemoryComfortDialog(
    preference: ComfortPreference,
    currentValue: String?,
    onDismiss: () -> Unit,
    viewModel: SettingsViewModel,
) {
    val colors = BydTheme.colors
    var value by remember(preference) { mutableStateOf(currentValue.orEmpty()) }
    var error by remember(preference) { mutableStateOf<String?>(null) }
    val fullMessage = stringResource(R.string.settings_assistant_memory_full)

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { BydModalHeader(title = stringResource(comfortLabelRes(preference)), onClose = onDismiss) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsTextField(
                    label = stringResource(R.string.settings_assistant_memory_comfort_field),
                    value = value,
                    onValueChange = {
                        value = it.take(MemoryStore.MAX_TEXT_CHARS)
                        error = null
                    },
                    keyboardType = KeyboardType.Text,
                )
                SettingHint(stringResource(R.string.settings_assistant_memory_comfort_hint))
                error?.let {
                    Text(it, color = colors.socRed, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        },
        confirmButton = {
            BydPrimaryButton(
                text = stringResource(R.string.settings_agent_memory_save),
                enabled = value.isNotBlank(),
                onClick = {
                    val outcome = viewModel.setMemoryComfort(preference, value.trim())
                    if (outcome is RememberOutcome.MemoryFull) {
                        error = fullMessage
                    } else {
                        onDismiss()
                    }
                },
            )
        },
        dismissButton = if (!currentValue.isNullOrBlank()) {
            {
                BydSecondaryButton(
                    text = stringResource(R.string.settings_assistant_memory_clear),
                    onClick = {
                        viewModel.clearMemoryComfort(preference)
                        onDismiss()
                    },
                )
            }
        } else null,
    )
}

/**
 * Saves one place slot: address search with candidates, "use current location", or a hand-typed
 * address. For a new extra place the label field is shown; editing an existing slot keeps its
 * label because the label is the slot's key.
 *
 * Each open dialog owns a save session from [SettingsViewModel.beginMemoryPlaceSession] and
 * reacts only to the save outcome stamped with that session.
 */
@Composable
private fun MemoryPlaceDialog(
    target: MemoryPlaceTarget,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    val memory = state.memory
    val initialSlot = when (target) {
        is MemoryPlaceTarget.Fixed -> target.slot
        is MemoryPlaceTarget.Extra -> target.slot
    }
    var labelText by remember(target) { mutableStateOf(initialSlot?.label.orEmpty()) }
    var address by remember(target) { mutableStateOf(initialSlot?.address.orEmpty()) }
    var lat by remember(target) { mutableStateOf(initialSlot?.lat) }
    var lon by remember(target) { mutableStateOf(initialSlot?.lon) }
    // Source precision of the current coordinates: EXACT for a live fix, else the picked candidate's precision.
    var coordPrecision by remember(target) { mutableStateOf(initialSlot?.coordPrecision) }
    var locationUnavailable by remember(target) { mutableStateOf(false) }
    // Save session of this dialog instance; 0 until the open effect obtains it.
    var saveSession by remember(target) { mutableStateOf(0L) }

    LaunchedEffect(target) {
        saveSession = viewModel.beginMemoryPlaceSession()
        viewModel.clearMemoryAddressSearch()
    }
    DisposableEffect(Unit) {
        onDispose {
            viewModel.resetMemoryPlaceSaveState()
            viewModel.clearMemoryAddressSearch()
        }
    }
    // Only the outcome of this dialog's own session is shown; a save from a closed dialog is ignored.
    val saveStatus = if (saveSession != 0L && memory.placeSaveSession == saveSession) {
        memory.placeSaveState
    } else {
        MemoryPlaceSaveState.IDLE
    }
    LaunchedEffect(saveStatus, saveSession) {
        if (saveSession != 0L && saveStatus == MemoryPlaceSaveState.SAVED) onDismiss()
    }

    val title = when (target) {
        is MemoryPlaceTarget.Fixed -> stringResource(
            if (target.label == MemoryStore.LABEL_HOME) R.string.settings_assistant_memory_place_home
            else R.string.settings_assistant_memory_place_work,
        )
        is MemoryPlaceTarget.Extra -> stringResource(
            if (target.slot == null) R.string.settings_assistant_memory_place_add_title
            else R.string.settings_assistant_memory_place_edit_title,
        )
    }
    val isNewExtra = target is MemoryPlaceTarget.Extra && target.slot == null
    val savedLabel = when (target) {
        is MemoryPlaceTarget.Fixed -> target.label
        is MemoryPlaceTarget.Extra -> target.slot?.label ?: normalizePlaceSlotLabel(labelText)
    }
    val labelReserved = isNewExtra &&
        (savedLabel == MemoryStore.LABEL_HOME || savedLabel == MemoryStore.LABEL_WORK)
    // Slots are keyed by the normalized label, so adding an existing name replaces that place.
    val labelExists = isNewExtra && !labelReserved && savedLabel.isNotEmpty() &&
        memory.places.any { it.label == savedLabel }
    val hasAddress = address.isNotBlank()
    val hasCoordinates = lat != null && lon != null
    val canSave = saveSession != 0L && savedLabel.isNotEmpty() && !labelReserved &&
        (hasAddress || hasCoordinates) && saveStatus != MemoryPlaceSaveState.SAVING

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { BydModalHeader(title = title, onClose = onDismiss) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (isNewExtra) {
                    SettingsTextField(
                        label = stringResource(R.string.settings_assistant_memory_place_label_field),
                        value = labelText,
                        onValueChange = { labelText = it.take(MemoryStore.MAX_TEXT_CHARS) },
                        keyboardType = KeyboardType.Text,
                    )
                    if (labelReserved) {
                        Text(
                            text = stringResource(R.string.settings_assistant_memory_place_name_reserved),
                            color = colors.socRed,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                    } else if (labelExists) {
                        Text(
                            text = stringResource(R.string.settings_assistant_memory_place_name_exists),
                            color = colors.socYellow,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
                SettingsTextField(
                    label = stringResource(R.string.settings_assistant_memory_place_address_field),
                    value = address,
                    onValueChange = { newValue ->
                        address = newValue
                        lat = null
                        lon = null
                        coordPrecision = null
                        locationUnavailable = false
                        if (memory.addressQuery != null) viewModel.clearMemoryAddressSearch()
                    },
                    keyboardType = KeyboardType.Text,
                )
                BydSecondaryButton(
                    text = stringResource(R.string.settings_assistant_memory_place_search),
                    onClick = { viewModel.searchMemoryAddress(address) },
                    enabled = hasAddress,
                    modifier = Modifier.fillMaxWidth(),
                )
                BydSecondaryButton(
                    text = stringResource(R.string.settings_assistant_memory_place_use_current),
                    onClick = {
                        val fix = viewModel.currentMemoryLocation()
                        if (fix == null) {
                            locationUnavailable = true
                        } else {
                            lat = fix.lat
                            lon = fix.lon
                            coordPrecision = COORD_PRECISION_EXACT
                            // Coordinates replace typed text so the slot links to a saved Place.
                            address = ""
                            locationUnavailable = false
                            viewModel.clearMemoryAddressSearch()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (locationUnavailable) {
                    Text(
                        text = stringResource(R.string.settings_assistant_memory_place_no_location),
                        color = colors.socYellow,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
                if (hasCoordinates) {
                    SettingHint(
                        stringResource(
                            R.string.settings_assistant_memory_coordinates,
                            lat ?: 0.0,
                            lon ?: 0.0,
                        ),
                    )
                }
                PlaceSearchResults(
                    memory = memory,
                    onPick = { candidate ->
                        val precision = candidate.precision.name
                        // A house-number address matched weaker than HOUSE keeps its text only (D3.3).
                        val keepCoordinates = keepsSlotCoordinates(candidate.formatted, precision)
                        address = candidate.formatted
                        lat = if (keepCoordinates) candidate.lat else null
                        lon = if (keepCoordinates) candidate.lon else null
                        coordPrecision = precision
                        locationUnavailable = false
                        viewModel.clearMemoryAddressSearch()
                    },
                )
                when (saveStatus) {
                    MemoryPlaceSaveState.FAILED -> Text(
                        text = stringResource(R.string.settings_assistant_memory_place_save_failed),
                        color = colors.socRed,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                    MemoryPlaceSaveState.MEMORY_FULL -> Text(
                        text = stringResource(R.string.settings_assistant_memory_full),
                        color = colors.socRed,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                    else -> Unit
                }
            }
        },
        confirmButton = {
            BydPrimaryButton(
                text = stringResource(R.string.settings_agent_memory_save),
                enabled = canSave,
                onClick = {
                    viewModel.saveMemoryPlace(
                        label = savedLabel,
                        address = address.trim().takeIf { it.isNotEmpty() },
                        lat = lat,
                        lon = lon,
                        session = saveSession,
                        coordPrecision = coordPrecision,
                    )
                },
            )
        },
        dismissButton = {
            BydSecondaryButton(
                text = stringResource(R.string.settings_cancel_button),
                onClick = onDismiss,
            )
        },
    )
}

/** Address-lookup progress and candidates below the address field of the place dialog. */
@Composable
private fun PlaceSearchResults(
    memory: MemoryUiState,
    onPick: (AddressCandidate) -> Unit,
) {
    val colors = BydTheme.colors
    when {
        memory.addressSearching -> SettingHint(stringResource(R.string.settings_assistant_memory_place_searching))
        memory.addressFailed -> Text(
            text = stringResource(R.string.settings_assistant_memory_place_search_failed),
            color = colors.socRed,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
        memory.addressQuery != null && memory.addressCandidates.isEmpty() ->
            SettingHint(stringResource(R.string.settings_assistant_memory_place_no_results))
        else -> memory.addressCandidates.forEach { candidate ->
            CandidateRow(candidate = candidate, onClick = { onPick(candidate) })
        }
    }
}

/** One address candidate; clickable with a focus border like [UnitChip] (PAT-010). */
@Composable
private fun CandidateRow(candidate: AddressCandidate, onClick: () -> Unit) {
    val colors = BydTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(10.dp)
    Surface(
        shape = shape,
        color = colors.navyMid,
        border = BorderStroke(1.dp, if (focused) colors.accentGreen else colors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = candidate.formatted,
                color = colors.textPrimary,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
            val candidateLat = candidate.lat
            val candidateLon = candidate.lon
            if (candidateLat != null && candidateLon != null) {
                Text(
                    text = stringResource(
                        R.string.settings_assistant_memory_coordinates,
                        candidateLat,
                        candidateLon,
                    ),
                    color = colors.textMuted,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

/** Confirmation for "Forget everything": the digests are cleared with the stored memory. */
@Composable
private fun MemoryForgetAllDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            BydModalHeader(
                title = stringResource(R.string.settings_agent_memory_forget_all),
                onClose = onDismiss,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.settings_assistant_memory_forget_all_confirm),
                color = BydTheme.colors.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        },
        confirmButton = {
            BydPrimaryButton(
                text = stringResource(R.string.settings_agent_memory_forget_all),
                onClick = onConfirm,
                destructive = true,
            )
        },
        dismissButton = {
            BydSecondaryButton(
                text = stringResource(R.string.settings_cancel_button),
                onClick = onDismiss,
            )
        },
    )
}

@StringRes
private fun comfortLabelRes(preference: ComfortPreference): Int = when (preference) {
    ComfortPreference.CLIMATE -> R.string.settings_agent_memory_slot_climate
    ComfortPreference.SEAT -> R.string.settings_agent_memory_slot_seat
}

@StringRes
private fun topicLabelRes(topic: MemoryTopic): Int = when (topic) {
    MemoryTopic.PREFERENCE -> R.string.settings_assistant_memory_topic_preference
    MemoryTopic.PERSON -> R.string.settings_assistant_memory_topic_person
    MemoryTopic.ROUTINE -> R.string.settings_assistant_memory_topic_routine
    MemoryTopic.VEHICLE -> R.string.settings_assistant_memory_topic_vehicle
    MemoryTopic.OTHER -> R.string.settings_assistant_memory_topic_other
}
