package com.bydmate.app.ui.settings

import android.text.format.DateFormat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.assistant.ports.ActiveMute
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteKind
import com.bydmate.app.ui.components.BydSecondaryButton

/**
 * Settings -> Assistant -> Messages -> Muted chats: the catch-up switch, the mutes in force and
 * muting a contact by search. Works without a connected phone.
 */
@Composable
internal fun AssistantMutedChatsPage(
    onBack: () -> Unit,
    viewModel: MutedChatsViewModel = hiltViewModel(),
) {
    val mutes by viewModel.mutes.collectAsStateWithLifecycle()
    val catchUp by viewModel.catchUp.collectAsStateWithLifecycle()
    val search by viewModel.search.collectAsStateWithLifecycle()
    DisposableEffect(Unit) { onDispose { viewModel.clearSearch() } }

    AssistantBackRow(onBack = onBack, label = stringResource(R.string.settings_v3_messages_title))
    SectionHeader(text = stringResource(R.string.settings_v3_messages_muted_title))

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_catch_up_title),
            description = stringResource(R.string.settings_v3_messages_catch_up_hint),
            checked = catchUp,
            onCheckedChange = viewModel::setCatchUp,
            traceId = "messages_mute_catch_up",
        )
    }

    AssistantV3Card {
        if (mutes.isEmpty()) SettingHint(stringResource(R.string.settings_v3_messages_muted_empty))
        mutes.forEachIndexed { index, mute ->
            if (index > 0) SettingDivider()
            MuteRow(mute = mute, viewModel = viewModel)
        }
    }

    AssistantV3Card {
        SettingSubhead(stringResource(R.string.settings_v3_messages_mute_contact_title))
        Column(modifier = Modifier.fillMaxWidth().revealOn(search.results)) {
            SettingsTextField(
                label = stringResource(R.string.settings_v3_messages_mute_search_field),
                value = search.query,
                onValueChange = viewModel::setQuery,
                keyboardType = KeyboardType.Text,
            )
            MuteSearchResults(search = search, viewModel = viewModel)
        }
        SettingHint(stringResource(R.string.settings_v3_messages_mute_groups_hint))
    }
}

/**
 * Scrolls the search field with its [results] into view when they change, the field at the top when
 * they don't all fit: the on-screen keyboard would otherwise cover them.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.revealOn(results: MuteContactResults): Modifier {
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(results) {
        if (results == MuteContactResults.Idle) return@LaunchedEffect
        withFrameNanos { } // let the results get their layout before asking to show them
        requester.bringIntoView()
    }
    return bringIntoViewRequester(requester)
}

/** One mute in force: whom, what is left of it and Remove. */
@Composable
private fun MuteRow(mute: ActiveMute, viewModel: MutedChatsViewModel) {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val locale = activeLocale()
    val remaining = mute.untilMs?.let {
        stringResource(R.string.settings_v3_messages_mute_until, viewModel.formatUntil(it, is24Hour, locale))
    } ?: stringResource(muteDurationLabel(mute.duration))
    SettingActionRow(
        title = if (mute.kind == MuteKind.EVERYONE) {
            stringResource(R.string.settings_v3_messages_mute_everyone)
        } else {
            mute.name
        },
        description = if (mute.kind == MuteKind.GROUP) {
            stringResource(R.string.settings_v3_messages_mute_group_value, remaining)
        } else {
            remaining
        },
        buttonLabel = stringResource(R.string.settings_v3_messages_mute_remove),
        onClick = { viewModel.unmute(mute.id) },
    )
}

/** Progress or matches of the search; the selected match shows the durations below it. */
@Composable
private fun MuteSearchResults(search: MuteContactSearch, viewModel: MutedChatsViewModel) {
    val focusManager = LocalFocusManager.current
    val hint = when (search.results) {
        MuteContactResults.Idle -> null
        is MuteContactResults.Found -> null
        MuteContactResults.Searching -> R.string.settings_assistant_memory_place_searching
        MuteContactResults.NothingFound -> R.string.settings_v3_messages_mute_nothing_found
        MuteContactResults.LoadingPhonebook -> R.string.settings_v3_messages_mute_loading
        MuteContactResults.NoPermission -> R.string.settings_v3_messages_mute_no_permission
        MuteContactResults.Unavailable -> R.string.settings_v3_messages_mute_unavailable
    }
    if (hint != null) SettingHint(stringResource(hint))
    val matches = (search.results as? MuteContactResults.Found)?.matches.orEmpty()
    matches.forEach { match ->
        BydSecondaryButton(
            text = match.name,
            onClick = {
                // Closes the keyboard, which would cover the durations.
                focusManager.clearFocus()
                viewModel.select(match)
            },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
        )
        if (match == search.selected) MuteDurationButtons(onSelect = viewModel::muteSelected)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MuteDurationButtons(onSelect: (MuteDuration) -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MuteDuration.FOR_CHAT.forEach { duration ->
            BydSecondaryButton(
                text = stringResource(muteDurationLabel(duration)),
                onClick = { onSelect(duration) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
}

private fun muteDurationLabel(duration: MuteDuration): Int = when (duration) {
    MuteDuration.TRIP -> R.string.settings_v3_messages_mute_trip
    MuteDuration.ONE_HOUR -> R.string.settings_v3_messages_mute_1h
    MuteDuration.FOUR_HOURS -> R.string.settings_v3_messages_mute_4h
    MuteDuration.TWELVE_HOURS -> R.string.settings_v3_messages_mute_12h
    MuteDuration.ALWAYS -> R.string.settings_v3_messages_mute_always
}
