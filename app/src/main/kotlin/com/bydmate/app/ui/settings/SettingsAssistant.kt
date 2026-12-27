@file:Suppress("TooManyFunctions") // one settings page: cards, rows and their small helpers

package com.bydmate.app.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Message
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.agent.CheckStatus
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.cluster.DEFAULT_VOICE_KEYCODE
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.ui.components.bydSwitchColors
import com.bydmate.app.ui.setup.SetupSecondaryButton
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.SttRoute
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import kotlin.math.roundToInt

private enum class AssistantPage(val subpage: String?) {
    MAIN(null),
    LANGUAGE(SettingsSearchIndex.SUBPAGE_ASSISTANT_LANGUAGE),
    CONNECTION(SettingsSearchIndex.SUBPAGE_ASSISTANT_CONNECTION),
    VOICE(SettingsSearchIndex.SUBPAGE_ASSISTANT_VOICE),
    STT(SettingsSearchIndex.SUBPAGE_ASSISTANT_STT),
    BUTTON(SettingsSearchIndex.SUBPAGE_ASSISTANT_BUTTON),
    MEMORY(SettingsSearchIndex.SUBPAGE_ASSISTANT_MEMORY),
    MORE(SettingsSearchIndex.SUBPAGE_ASSISTANT_MORE),
    PHONE_LINK(SettingsSearchIndex.SUBPAGE_ASSISTANT_PHONE_LINK),
    CALENDAR(SettingsSearchIndex.SUBPAGE_ASSISTANT_CALENDAR),
    MESSAGES(SettingsSearchIndex.SUBPAGE_ASSISTANT_MESSAGES),
    MUTED_CHATS(SettingsSearchIndex.SUBPAGE_ASSISTANT_MUTED_CHATS),
    CALLS(SettingsSearchIndex.SUBPAGE_ASSISTANT_CALLS),
    PROACTIVE(SettingsSearchIndex.SUBPAGE_ASSISTANT_PROACTIVE),
    ;

    companion object {
        /** The subpage matching [subpage], or null for the root and unknown ids. */
        fun forSubpage(subpage: String?): AssistantPage? =
            entries.firstOrNull { it.subpage != null && it.subpage == subpage }
    }
}

private data class KeyPillSpec(
    val icon: ImageVector,
    val iconTint: Color,
    val text: String,
    val textColor: Color,
)

private fun primaryKeyBlank(state: SettingsUiState, primaryId: String): Boolean = when (primaryId) {
    LlmConnectionResolver.ID_GOOGLE -> state.googleApiKey.isBlank()
    LlmConnectionResolver.ID_OPENCODE_GO -> state.openCodeGoApiKey.isBlank()
    LlmConnectionResolver.ID_CUSTOM -> state.customApiKey.isBlank()
    else -> state.openRouterApiKey.isBlank()
}

/**
 * Assistant settings content: the main page and its subpages. The open subpage is controlled by
 * [activeSubpage] (a `SettingsSearchIndex.SUBPAGE_ASSISTANT_*` id, or null for the main page) so
 * search results and deep links land on the right page; navigation reports the new id through
 * [onSelectSubpage].
 *
 * The main page's phone-link section card and each phone-dependent subpage explain that phone
 * features need the separate BYDMate Link app paired, show the link/capability status in place
 * and open the Phone link page for pairing (SET-09).
 */
@Composable
internal fun VoiceSettingsContent(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigateToVoiceJournal: () -> Unit,
    onNavigateToSessionTranscripts: () -> Unit,
    onNavigateToAgentChat: () -> Unit,
    activeSubpage: String?,
    onSelectSubpage: (String?) -> Unit,
    onOpenAssistantSetup: () -> Unit = {},
    paneScrollState: ScrollState? = null,
) {
    val context = LocalContext.current
    val linkModel: AssistantV3LinkViewModel = hiltViewModel()
    val linkCapabilities by linkModel.capabilities.collectAsStateWithLifecycle()
    val linkState by linkModel.linkState.collectAsStateWithLifecycle()
    val page = AssistantPage.forSubpage(activeSubpage) ?: AssistantPage.MAIN
    val phoneCapabilities = listOf(
        ContractNames.CAP_CALENDAR,
        ContractNames.CAP_MESSAGES,
        ContractNames.CAP_CALLS,
    )
    val anyPhoneReady = phoneCapabilities.any { phoneCapabilityReady(linkState, linkCapabilities, it) }
    val anyPhoneActive = phoneCapabilities.any { phoneCapabilityActive(linkState, linkCapabilities, it) }
    val readyCapability = phoneCapabilities.firstOrNull {
        phoneCapabilityReady(linkState, linkCapabilities, it)
    }
    val phoneStatus = phoneCapabilityReason(
        linkState,
        linkCapabilities,
        readyCapability ?: ContractNames.CAP_CALENDAR,
    )

    // A subpage id from another section (or a stale link) must not trap the single-pane back button.
    LaunchedEffect(activeSubpage) {
        if (activeSubpage != null && AssistantPage.forSubpage(activeSubpage) == null) {
            onSelectSubpage(null)
        }
    }

    val openPage: (AssistantPage) -> Unit = { target ->
        if (page != target) {
            Trace.event(TraceArea.USER, "assistant_page", "page" to target.name)
            onSelectSubpage(target.subpage)
        }
    }

    LaunchedEffect(page) {
        paneScrollState?.scrollTo(0)
    }

    BackHandler(enabled = page != AssistantPage.MAIN) {
        openPage(if (page == AssistantPage.MUTED_CHATS) AssistantPage.MESSAGES else AssistantPage.MAIN)
    }

    // RECORD_AUDIO permission flow for the main assistant switch.
    var pendingVoiceEnable by remember { mutableStateOf(false) }
    val audioPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && pendingVoiceEnable) {
            viewModel.setVoiceEnabled(true)
        }
        pendingVoiceEnable = false
    }

    val toggleAssistant: (Boolean) -> Unit = { on ->
        Trace.event(TraceArea.USER, "assistant_switch", "on" to on)
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (on && !hasPerm) {
            pendingVoiceEnable = true
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            viewModel.setVoiceEnabled(on)
        }
    }

    val openPhoneLink: () -> Unit = { openPage(AssistantPage.PHONE_LINK) }

    when (page) {
        AssistantPage.MAIN -> {
            AssistantStatusCard(
                state = state,
                onToggleAssistant = toggleAssistant,
                onOpenWizard = {
                    Trace.event(TraceArea.USER, "settings_open_assistant_setup")
                    onOpenAssistantSetup()
                },
                onOpenPage = openPage,
            )
            SectionHeader(text = stringResource(R.string.settings_assistant_conversation_section))
            AssistantConversationCard(state = state, viewModel = viewModel)
            SectionHeader(text = stringResource(R.string.settings_assistant_cards_section))
            AssistantCardsCard(state = state, viewModel = viewModel)
            SectionHeader(text = stringResource(R.string.settings_assistant_calls_section))
            AssistantCallsCard(state = state, viewModel = viewModel)
            SectionHeader(text = stringResource(R.string.settings_assistant_persona_header))
            AssistantPersonaAndRoutingCard(state = state, viewModel = viewModel)
            AssistantNavRow(
                title = stringResource(R.string.settings_agent_memory_title),
                hint = stringResource(R.string.settings_agent_memory_hint),
                icon = Icons.Outlined.Bookmarks,
                onClick = { openPage(AssistantPage.MEMORY) },
            )
            AssistantNavRow(
                title = stringResource(R.string.settings_assistant_more_title),
                hint = stringResource(R.string.settings_assistant_more_hint),
                icon = Icons.Outlined.Tune,
                onClick = { openPage(AssistantPage.MORE) },
            )
            SectionHeader(text = stringResource(R.string.settings_v3_nav_section_title))
            PhoneLinkRequirementCard(
                title = stringResource(R.string.settings_v3_assistant_requirement_title),
                ready = anyPhoneReady,
                active = anyPhoneActive,
                status = phoneStatus,
                onOpenPhoneLink = { openPage(AssistantPage.PHONE_LINK) },
                explanation = stringResource(R.string.settings_v3_assistant_requirement_hint),
                showSetupHelp = linkState is LinkState.Unpaired,
            )
            AssistantNavRow(
                title = stringResource(R.string.settings_v3_nav_phone_link_title),
                hint = stringResource(R.string.settings_v3_nav_phone_link_hint),
                icon = Icons.Outlined.PhoneAndroid,
                onClick = { openPage(AssistantPage.PHONE_LINK) },
            )
            AssistantNavRow(
                title = stringResource(R.string.settings_v3_nav_calendar_title),
                hint = stringResource(R.string.settings_v3_nav_calendar_hint),
                icon = Icons.Outlined.CalendarMonth,
                onClick = { openPage(AssistantPage.CALENDAR) },
            )
            AssistantNavRow(
                title = stringResource(R.string.settings_v3_nav_messages_title),
                hint = stringResource(R.string.settings_v3_nav_messages_hint),
                icon = Icons.Outlined.Message,
                onClick = { openPage(AssistantPage.MESSAGES) },
            )
            AssistantNavRow(
                title = stringResource(R.string.settings_v3_nav_calls_title),
                hint = stringResource(R.string.settings_v3_nav_calls_hint),
                icon = Icons.Outlined.Call,
                onClick = { openPage(AssistantPage.CALLS) },
            )
            AssistantNavRow(
                title = stringResource(R.string.settings_v3_nav_proactive_title),
                hint = stringResource(R.string.settings_v3_nav_proactive_hint),
                icon = Icons.Outlined.AutoAwesome,
                onClick = { openPage(AssistantPage.PROACTIVE) },
            )
        }
        AssistantPage.LANGUAGE -> AssistantLanguagePage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenConnection = { openPage(AssistantPage.CONNECTION) },
        )
        AssistantPage.CONNECTION -> AssistantConnectionPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
        )
        AssistantPage.VOICE -> AssistantVoicePage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenConnection = { openPage(AssistantPage.CONNECTION) },
            onOpenLanguage = { openPage(AssistantPage.LANGUAGE) },
            onOpenStt = { openPage(AssistantPage.STT) },
        )
        AssistantPage.STT -> AssistantSttPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenConnection = { openPage(AssistantPage.CONNECTION) },
            onOpenLanguage = { openPage(AssistantPage.LANGUAGE) },
        )
        AssistantPage.BUTTON -> AssistantButtonPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
        )
        AssistantPage.MEMORY -> AssistantMemoryPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
        )
        AssistantPage.MORE -> AssistantMorePage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenStt = { openPage(AssistantPage.STT) },
            onNavigateToVoiceJournal = onNavigateToVoiceJournal,
            onNavigateToSessionTranscripts = onNavigateToSessionTranscripts,
            onNavigateToAgentChat = onNavigateToAgentChat,
        )
        AssistantPage.PHONE_LINK -> SettingsPhoneLinkPage(
            onBack = { openPage(AssistantPage.MAIN) },
        )
        AssistantPage.CALENDAR -> AssistantCalendarPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenPhoneLink = openPhoneLink,
        )
        AssistantPage.MESSAGES -> AssistantMessagesPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenPhoneLink = openPhoneLink,
            onOpenMutedChats = { openPage(AssistantPage.MUTED_CHATS) },
        )
        AssistantPage.MUTED_CHATS -> AssistantMutedChatsPage(
            onBack = { openPage(AssistantPage.MESSAGES) },
        )
        AssistantPage.CALLS -> AssistantCallsPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenPhoneLink = openPhoneLink,
        )
        AssistantPage.PROACTIVE -> AssistantProactivePage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenPhoneLink = openPhoneLink,
        )
    }
}

/** Back row of an assistant subpage; [label] names the page it returns to. */
@Composable
internal fun AssistantBackRow(
    onBack: () -> Unit,
    label: String = stringResource(R.string.settings_section_voice_agent),
) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onBack)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            color = colors.textSecondary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun AssistantStatusCard(
    state: SettingsUiState,
    onToggleAssistant: (Boolean) -> Unit,
    onOpenWizard: () -> Unit,
    onOpenPage: (AssistantPage) -> Unit,
) {
    val colors = BydTheme.colors
    val borderColor = if (state.voiceEnabled) colors.accentGreen.copy(alpha = 0.3f) else colors.cardBorder
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.5.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onToggleAssistant(!state.voiceEnabled) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (state.voiceEnabled) colors.accentGreen else colors.textMuted),
                )
                Text(
                    text = stringResource(
                        if (state.voiceEnabled) R.string.settings_assistant_status_on
                        else R.string.settings_assistant_status_off,
                    ),
                    color = colors.textPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SetupSecondaryButton(
                    text = stringResource(R.string.settings_assistant_setup_again),
                    icon = Icons.Outlined.RestartAlt,
                    onClick = onOpenWizard,
                )
                Switch(
                    checked = state.voiceEnabled,
                    onCheckedChange = onToggleAssistant,
                    colors = bydSwitchColors(),
                )
            }

            AssistantKeyStatusPill(
                state = state,
                onClick = { onOpenPage(AssistantPage.CONNECTION) },
            )

            AssistantSummaryTiles(
                state = state,
                onOpenPage = onOpenPage,
            )
        }
    }
}

@Composable
private fun AssistantKeyStatusPill(
    state: SettingsUiState,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    val locale = activeLocale()
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    val pill = if (!state.agentEnabled) {
        KeyPillSpec(
            icon = Icons.Outlined.CloudOff,
            iconTint = colors.textSecondary,
            text = stringResource(R.string.settings_assistant_works_offline),
            textColor = colors.textSecondary,
        )
    } else if (primaryKeyBlank(state, primaryId)) {
        // A skipped key step must not read as "not checked": there is nothing to check yet.
        KeyPillSpec(
            icon = Icons.Outlined.ErrorOutline,
            iconTint = colors.socYellow,
            text = stringResource(R.string.settings_conn_key_not_set),
            textColor = colors.socYellow,
        )
    } else {
        val status = state.connChecks[primaryId] ?: CheckStatus.Unchecked
        when (val line = KeyCheckLine.of(status, locale = locale)) {
            is KeyCheckLine.Today -> KeyPillSpec(
                icon = Icons.Outlined.CheckCircle,
                iconTint = colors.accentGreen,
                text = stringResource(R.string.settings_assistant_key_checked_today, line.time),
                textColor = colors.textSecondary,
            )
            is KeyCheckLine.OnDate -> KeyPillSpec(
                icon = Icons.Outlined.CheckCircle,
                iconTint = colors.accentGreen,
                text = stringResource(R.string.settings_assistant_key_checked_date, line.date),
                textColor = colors.textSecondary,
            )
            KeyCheckLine.Failed -> KeyPillSpec(
                icon = Icons.Outlined.ErrorOutline,
                iconTint = colors.socYellow,
                text = stringResource(R.string.settings_assistant_key_failed),
                textColor = colors.socYellow,
            )
            KeyCheckLine.Unchecked -> KeyPillSpec(
                icon = Icons.Outlined.Info,
                iconTint = colors.textMuted,
                text = stringResource(R.string.settings_assistant_key_unchecked),
                textColor = colors.textSecondary,
            )
        }
    }

    Surface(
        shape = RoundedCornerShape(99.dp),
        color = colors.navyMid,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(99.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = pill.icon,
                contentDescription = null,
                tint = pill.iconTint,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = pill.text,
                color = pill.textColor,
                fontSize = 14.sp,
                lineHeight = 19.sp,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun AssistantSummaryTiles(
    state: SettingsUiState,
    onOpenPage: (AssistantPage) -> Unit,
) {
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    val connValue = if (state.agentEnabled) {
        when (primaryId) {
            LlmConnectionResolver.ID_GOOGLE -> stringResource(R.string.setup_conn_google_title)
            LlmConnectionResolver.ID_OPENCODE_GO -> stringResource(R.string.setup_conn_opencode_go_title)
            LlmConnectionResolver.ID_CUSTOM -> state.customName.ifBlank {
                stringResource(R.string.settings_conn_custom_title)
            }
            else -> "OpenRouter"
        }
    } else {
        stringResource(R.string.settings_assistant_tile_offline)
    }
    val connSecondLine = if (state.agentEnabled) {
        when (primaryId) {
            LlmConnectionResolver.ID_GOOGLE -> state.googleModel.ifBlank { LlmConnectionResolver.DEFAULT_GOOGLE_MODEL }
            LlmConnectionResolver.ID_OPENCODE_GO -> state.openCodeGoModel.ifBlank { LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL }
            LlmConnectionResolver.ID_CUSTOM -> state.customModel.ifBlank { null }
            else -> state.openRouterModelName.ifBlank { state.openRouterModel }.ifBlank { null }
        }
    } else {
        null
    }

    val voiceLanguage = VoiceLanguage.fromCode(state.voiceLanguage)
    val langSecondLine = stringResource(
        if (voiceLanguage.offline) R.string.settings_assistant_lang_offline_and_online
        else R.string.settings_assistant_lang_online_only,
    )

    val currentGender = if (state.agentGender == "f") TtsGender.FEMALE else TtsGender.MALE
    val (voiceValue, voiceSecondLine) = if (!state.ttsEnabled) {
        stringResource(R.string.settings_assistant_voice_off) to null
    } else {
        when (state.ttsSource) {
            OnlineVoiceCatalog.GEMINI -> {
                onlineVoiceTileValue(OnlineVoiceCatalog.GEMINI, currentGender, voiceLanguage, state) to
                    stringResource(R.string.settings_assistant_voice_online_sub)
            }
            OnlineVoiceCatalog.SEED -> {
                onlineVoiceTileValue(OnlineVoiceCatalog.SEED, currentGender, voiceLanguage, state) to
                    stringResource(R.string.settings_assistant_voice_online_sub)
            }
            OnlineVoiceCatalog.ELEVENLABS -> {
                onlineVoiceTileValue(OnlineVoiceCatalog.ELEVENLABS, currentGender, voiceLanguage, state) to
                    stringResource(R.string.settings_assistant_voice_online_sub)
            }
            OnlineProviderCatalog.MINIMAX -> "MiniMax" to stringResource(R.string.settings_assistant_voice_online_sub)
            else -> stringResource(TtsVoiceCatalog.byId(state.ttsVoice).labelRes) to
                stringResource(R.string.settings_assistant_voice_offline_sub)
        }
    }

    val buttonValue = steeringButtonLabel(
        if (state.voiceKeycode == 0) DEFAULT_VOICE_KEYCODE else state.voiceKeycode,
    )

    val langTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_language),
            value = voiceLanguage.nativeName,
            secondLine = langSecondLine,
            onClick = { onOpenPage(AssistantPage.LANGUAGE) },
            modifier = mod,
        )
    }
    val connTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_connection),
            value = connValue,
            secondLine = connSecondLine,
            onClick = { onOpenPage(AssistantPage.CONNECTION) },
            modifier = mod,
        )
    }
    val voiceTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_voice),
            value = voiceValue,
            secondLine = voiceSecondLine,
            onClick = { onOpenPage(AssistantPage.VOICE) },
            modifier = mod,
        )
    }
    val buttonTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_button),
            value = buttonValue,
            secondLine = null,
            onClick = { onOpenPage(AssistantPage.BUTTON) },
            modifier = mod,
        )
    }

    val wrapTiles = LocalDensity.current.fontScale >= 1.25f
    if (!wrapTiles) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            langTile(Modifier.weight(1f).fillMaxHeight())
            connTile(Modifier.weight(1f).fillMaxHeight())
            voiceTile(Modifier.weight(1f).fillMaxHeight())
            buttonTile(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                langTile(Modifier.weight(1f).fillMaxHeight())
                connTile(Modifier.weight(1f).fillMaxHeight())
            }
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                voiceTile(Modifier.weight(1f).fillMaxHeight())
                buttonTile(Modifier.weight(1f).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun onlineVoiceTileValue(
    source: String,
    gender: TtsGender,
    language: VoiceLanguage,
    state: SettingsUiState,
): String {
    val stored = state.onlineVoiceSelection[OnlineVoiceCatalog.prefKey(source, gender)]
    val voice = OnlineVoiceCatalog.resolve(source, gender, stored, language)
        ?: OnlineVoiceCatalog.resolve(source, gender, stored)
    val voiceName = voice.labelRes?.let { stringResource(it) } ?: voice.id
    val providerLabel = OnlineProviderCatalog.byId(source)?.label ?: source
    return "$providerLabel · $voiceName"
}

@Composable
private fun AssistantTile(
    label: String,
    value: String,
    secondLine: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.navyMid,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = modifier
            .heightIn(min = 88.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                color = colors.textMuted,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                color = colors.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!secondLine.isNullOrBlank()) {
                Text(
                    text = secondLine,
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.weight(1f, fill = true))
            Text(
                text = stringResource(R.string.settings_assistant_tile_change),
                color = colors.accentGreen,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/**
 * Conversation rows: idle minutes, follow-up listening, silence threshold, live transcription,
 * wait cue, reply style, earlier today.
 */
@Composable
private fun AssistantConversationCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            var idleMinutes by remember(state.assistantIdleMinutes) { mutableStateOf(state.assistantIdleMinutes) }
            SettingSliderRow(
                title = stringResource(R.string.settings_session_window_label),
                description = stringResource(R.string.settings_session_window_hint),
                value = idleMinutes.toFloat(),
                onValueChange = { idleMinutes = it.roundToInt() },
                valueRange = AssistantSettings.MIN_IDLE_MINUTES.toFloat()..AssistantSettings.MAX_IDLE_MINUTES.toFloat(),
                valueLabel = stringResource(R.string.settings_session_window_value, idleMinutes),
                steps = AssistantSettings.MAX_IDLE_MINUTES - AssistantSettings.MIN_IDLE_MINUTES - 1,
                onValueChangeFinished = { viewModel.setAssistantIdleMinutes(idleMinutes) },
            )
            SettingDivider()
            // Options follow [AssistantSettings.FOLLOW_UP_SECONDS] order: 0 / 5 / 8 / 15 s.
            val followUpOptions = listOf(
                stringResource(R.string.settings_assistant_follow_up_off),
                stringResource(R.string.settings_assistant_follow_up_value, 5),
                stringResource(R.string.settings_assistant_follow_up_value, 8),
                stringResource(R.string.settings_assistant_follow_up_value, 15),
            )
            SettingChipRow(
                title = stringResource(R.string.settings_assistant_follow_up_label),
                description = stringResource(R.string.settings_assistant_follow_up_hint),
                options = followUpOptions,
                selectedIndex = AssistantSettings.FOLLOW_UP_SECONDS
                    .indexOf(state.assistantFollowUpSec)
                    .takeIf { it >= 0 }
                    ?: AssistantSettings.FOLLOW_UP_SECONDS.indexOf(AssistantSettings.DEFAULT_FOLLOW_UP_SEC),
                onSelect = { index ->
                    AssistantSettings.FOLLOW_UP_SECONDS.getOrNull(index)
                        ?.let(viewModel::setAssistantFollowUpSec)
                },
            )
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_question_long_wait_label),
                description = stringResource(R.string.settings_assistant_question_long_wait_hint),
                checked = state.assistantQuestionLongWait,
                onCheckedChange = viewModel::setAssistantQuestionLongWait,
                traceId = "assistant_question_long_wait",
            )
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_speaker_seats_label),
                description = stringResource(R.string.settings_assistant_speaker_seats_hint),
                checked = state.assistantSpeakerSeats,
                onCheckedChange = viewModel::setAssistantSpeakerSeats,
                traceId = "assistant_speaker_seats",
            )
            SettingDivider()
            SettingSliderWithFieldRow(
                title = stringResource(R.string.settings_assistant_silence_threshold_label),
                description = stringResource(R.string.settings_assistant_silence_threshold_hint),
                value = state.assistantSilenceThresholdMs,
                onCommit = viewModel::setAssistantSilenceThresholdMs,
                valueRange = AssistantSettings.MIN_SILENCE_THRESHOLD_MS..AssistantSettings.MAX_SILENCE_THRESHOLD_MS,
                valueLabel = { ms -> stringResource(R.string.settings_assistant_silence_threshold_value, ms) },
                steps = (AssistantSettings.MAX_SILENCE_THRESHOLD_MS - AssistantSettings.MIN_SILENCE_THRESHOLD_MS) /
                    SILENCE_THRESHOLD_SLIDER_STEP_MS - 1,
                fieldLabel = stringResource(R.string.settings_assistant_silence_threshold_field_label),
                rangeError = stringResource(
                    R.string.settings_assistant_silence_threshold_range_error,
                    AssistantSettings.MIN_SILENCE_THRESHOLD_MS,
                    AssistantSettings.MAX_SILENCE_THRESHOLD_MS,
                ),
            )
            SettingDivider()
            val liveRoute = sttRouteFor(VoiceLanguage.fromCode(state.voiceLanguage), state)
            // route.partials folds in the toggle itself, so check readiness + capability instead.
            val livePartialsAvailable = (liveRoute as? SttRoute.Offline)
                ?.takeIf { it.ready }?.spec?.partialsCapable == true
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_live_transcription_label),
                description = stringResource(
                    if (livePartialsAvailable) R.string.settings_assistant_live_transcription_hint
                    else R.string.settings_assistant_live_transcription_unavailable_hint,
                ),
                checked = state.assistantLiveTranscription,
                onCheckedChange = { viewModel.setAssistantLiveTranscription(it) },
                traceId = "assistant_live_transcription",
            )
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_wait_cue_label),
                description = stringResource(R.string.settings_assistant_wait_cue_hint),
                checked = state.assistantWaitCue,
                onCheckedChange = { viewModel.setAssistantWaitCue(it) },
                traceId = "assistant_wait_cue",
            )
            SettingDivider()
            SettingChipRow(
                title = stringResource(R.string.settings_assistant_reply_style_label),
                description = stringResource(R.string.settings_assistant_reply_style_hint),
                options = listOf(
                    stringResource(R.string.settings_assistant_reply_style_brief),
                    stringResource(R.string.settings_assistant_reply_style_normal),
                ),
                selectedIndex = ReplyStyle.entries.indexOf(state.assistantReplyStyle).coerceAtLeast(0),
                onSelect = { index ->
                    ReplyStyle.entries.getOrNull(index)?.let(viewModel::setAssistantReplyStyle)
                },
            )
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_earlier_today_label),
                description = stringResource(R.string.settings_assistant_earlier_today_hint),
                checked = state.assistantEarlierToday,
                onCheckedChange = { viewModel.setAssistantEarlierToday(it) },
                traceId = "assistant_earlier_today",
            )
        }
    }
}

/** Card rows: the show-cards switch, card time on screen, card text size and preferred card position. */
@Composable
private fun AssistantCardsCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_cards_label),
                description = stringResource(R.string.settings_assistant_cards_hint),
                checked = state.assistantCards,
                onCheckedChange = { viewModel.setAssistantCards(it) },
                traceId = "assistant_cards",
            )
            SettingDivider()
            // Options follow [AssistantSettings.CARD_SECONDS] order: 10 / 15 / 20 / 30 s.
            val cardSecondsOptions = listOf(
                stringResource(R.string.settings_assistant_card_seconds_value, 10),
                stringResource(R.string.settings_assistant_card_seconds_value, 15),
                stringResource(R.string.settings_assistant_card_seconds_value, 20),
                stringResource(R.string.settings_assistant_card_seconds_value, 30),
            )
            SettingChipRow(
                title = stringResource(R.string.settings_assistant_card_seconds_label),
                description = stringResource(R.string.settings_assistant_card_seconds_hint),
                options = cardSecondsOptions,
                selectedIndex = AssistantSettings.CARD_SECONDS
                    .indexOf(state.assistantCardSeconds)
                    .takeIf { it >= 0 }
                    ?: AssistantSettings.CARD_SECONDS.indexOf(AssistantSettings.DEFAULT_CARD_SECONDS),
                onSelect = { index ->
                    AssistantSettings.CARD_SECONDS.getOrNull(index)?.let(viewModel::setAssistantCardSeconds)
                },
            )
            SettingDivider()
            SettingChipRow(
                title = stringResource(R.string.settings_assistant_card_text_size_label),
                description = stringResource(R.string.settings_assistant_card_text_size_hint),
                options = listOf(
                    stringResource(R.string.settings_assistant_card_text_size_standard),
                    stringResource(R.string.settings_assistant_card_text_size_large),
                ),
                selectedIndex = CardTextSize.entries.indexOf(state.assistantCardTextSize).coerceAtLeast(0),
                onSelect = { index ->
                    CardTextSize.entries.getOrNull(index)?.let(viewModel::setAssistantCardTextSize)
                },
            )
            SettingDivider()
            CardPositionRow(
                selected = state.assistantCardPosition,
                onSelect = viewModel::setAssistantCardPosition,
            )
        }
    }
}

/**
 * Preferred card position row: one chip per [AssistantCardPosition] entry, in enum order
 * (Below / Above / Left / Right). [onSelect] receives the position for the tapped chip.
 */
@Composable
private fun CardPositionRow(selected: AssistantCardPosition, onSelect: (AssistantCardPosition) -> Unit) {
    SettingChipRow(
        title = stringResource(R.string.settings_assistant_card_position_label),
        description = stringResource(R.string.settings_assistant_card_position_hint),
        options = listOf(
            stringResource(R.string.settings_assistant_card_position_below),
            stringResource(R.string.settings_assistant_card_position_above),
            stringResource(R.string.settings_assistant_card_position_left),
            stringResource(R.string.settings_assistant_card_position_right),
        ),
        selectedIndex = AssistantCardPosition.entries.indexOf(selected).coerceAtLeast(0),
        onSelect = { index ->
            AssistantCardPosition.entries.getOrNull(index)?.let(onSelect)
        },
    )
}

/** Call rows: always ask before dialing and speak the announcement before dialing. */
@Composable
private fun AssistantCallsCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_confirm_all_calls_label),
                description = stringResource(R.string.settings_assistant_confirm_all_calls_hint),
                checked = state.assistantConfirmAllCalls,
                onCheckedChange = { viewModel.setAssistantConfirmAllCalls(it) },
                traceId = "assistant_confirm_all_calls",
            )
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_announce_calls_label),
                description = stringResource(R.string.settings_assistant_announce_calls_hint),
                checked = state.assistantAnnounceCalls,
                onCheckedChange = { viewModel.setAssistantAnnounceCalls(it) },
                traceId = "assistant_announce_calls",
            )
        }
    }
}

/** Persona, route navigator and place-search card on the assistant main page. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantPersonaAndRoutingCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsTextField(
                label = stringResource(R.string.settings_agent_name_label),
                value = state.agentName,
                onValueChange = { viewModel.setAgentName(it) },
                keyboardType = KeyboardType.Text,
            )
            SettingHint(stringResource(R.string.settings_agent_name_hint))
            SettingDivider()
            LaunchedEffect(Unit) { viewModel.refreshVoicePersonaState() }
            val visiblePersonas = com.bydmate.app.voice.SeasonalPersonaUnlock.visiblePersonas(
                unlocked = state.seasonalPersonasUnlocked,
                currentPersonaId = state.agentPersona,
            )
            val personaLabelRes = mapOf(
                AgentPersona.SNARKY to R.string.settings_persona_snarky,
                AgentPersona.NAVIGATOR to R.string.settings_persona_navigator,
                AgentPersona.ENGINEER to R.string.settings_persona_engineer,
                AgentPersona.BAD_SANTA to R.string.settings_persona_bad_santa,
                AgentPersona.KIND_REINDEER to R.string.settings_persona_kind_reindeer,
            )
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_agent_persona_label),
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    visiblePersonas.forEach { persona ->
                        UnitChip(
                            label = stringResource(personaLabelRes.getValue(persona)),
                            selected = state.agentPersona == persona.id,
                            onClick = { viewModel.setAgentPersona(persona.id) },
                        )
                    }
                }
            }
            SettingDivider()
            val routeNavigatorIds = listOf(
                RouteNavigatorUris.GOOGLE,
                RouteNavigatorUris.YANDEX,
                RouteNavigatorUris.DGIS,
                RouteNavigatorUris.MAPS,
                RouteNavigatorUris.WAZE,
            )
            SettingChipRow(
                title = stringResource(R.string.settings_route_navigator_label),
                description = stringResource(R.string.settings_route_navigator_hint),
                options = listOf(
                    stringResource(R.string.settings_route_navigator_google),
                    stringResource(R.string.settings_route_navigator_yandex),
                    stringResource(R.string.settings_route_navigator_dgis),
                    stringResource(R.string.settings_route_navigator_maps),
                    stringResource(R.string.settings_route_navigator_waze),
                ),
                selectedIndex = routeNavigatorIds.indexOf(state.routeNavigator).coerceAtLeast(0),
                onSelect = { viewModel.setRouteNavigator(routeNavigatorIds[it]) },
            )
            if (state.routeNavigator == RouteNavigatorUris.GOOGLE) {
                SettingDivider()
                val multistopModes = GoogleMultistopMode.entries
                SettingChipRow(
                    title = stringResource(R.string.settings_assistant_google_multistop_mode_label),
                    description = stringResource(R.string.settings_assistant_google_multistop_mode_hint),
                    options = multistopModes.map { mode ->
                        stringResource(
                            when (mode) {
                                GoogleMultistopMode.LEGS ->
                                    R.string.settings_assistant_google_multistop_mode_legs
                                GoogleMultistopMode.NATIVE ->
                                    R.string.settings_assistant_google_multistop_mode_native
                            },
                        )
                    },
                    selectedIndex = multistopModes.indexOf(state.googleMultistopMode).coerceAtLeast(0),
                    onSelect = { index ->
                        multistopModes.getOrNull(index)?.let { viewModel.setGoogleMultistopMode(it) }
                    },
                )
            }
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_assistant_capture_navigator_text_label),
                description = stringResource(R.string.settings_assistant_capture_navigator_text_hint),
                checked = state.captureNavigatorText,
                onCheckedChange = { viewModel.setCaptureNavigatorText(it) },
                traceId = "assistant_capture_navigator_text",
            )
            SettingDivider()
            val poiSourceIds = listOf(POI_SOURCE_AUTO, POI_SOURCE_OSM, POI_SOURCE_GOOGLE, POI_SOURCE_BRAVE)
            SettingChipRow(
                title = stringResource(R.string.settings_poi_source_label),
                description = stringResource(R.string.settings_poi_source_hint),
                options = listOf(
                    stringResource(R.string.settings_poi_source_auto),
                    stringResource(R.string.settings_poi_source_osm),
                    stringResource(R.string.settings_poi_source_google),
                    stringResource(R.string.settings_poi_source_brave),
                ),
                selectedIndex = poiSourceIds.indexOf(state.poiSource.ifBlank { POI_SOURCE_AUTO })
                    .coerceAtLeast(0),
                onSelect = { viewModel.setPoiSource(poiSourceIds[it]) },
            )
            SettingsTextField(
                label = stringResource(R.string.settings_maps_key_label),
                value = state.googleMapsApiKey,
                onValueChange = { viewModel.setGoogleMapsApiKey(it) },
                keyboardType = KeyboardType.Password,
                secret = true,
            )
            SettingHint(stringResource(R.string.settings_maps_key_hint))
        }
    }
}

/** Navigation row to an assistant subpage: leading [icon], title, one-line hint and a chevron. */
@Composable
private fun AssistantNavRow(title: String, hint: String, icon: ImageVector, onClick: () -> Unit) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(24.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = colors.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = hint,
                    color = colors.textMuted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** Slider granularity of the silence threshold in milliseconds; the text field accepts any value. */
private const val SILENCE_THRESHOLD_SLIDER_STEP_MS = 100

/** `poi_source` picker values; "auto" is stored blank, matching the resolver's contract. */
private const val POI_SOURCE_AUTO = "auto"
private const val POI_SOURCE_OSM = "osm"
private const val POI_SOURCE_GOOGLE = "google"
private const val POI_SOURCE_BRAVE = "brave"
