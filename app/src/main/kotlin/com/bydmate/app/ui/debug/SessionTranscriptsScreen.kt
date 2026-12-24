@file:Suppress("TooManyFunctions") // one debug screen: a composable per transcript section and its small parts

package com.bydmate.app.ui.debug

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.BuildConfig
import com.bydmate.app.R
import com.bydmate.app.assistant.core.SessionTranscript
import com.bydmate.app.assistant.core.TranscriptCompaction
import com.bydmate.app.assistant.core.TranscriptDurations
import com.bydmate.app.assistant.core.TranscriptError
import com.bydmate.app.assistant.core.TranscriptInput
import com.bydmate.app.assistant.core.TranscriptLlmOutput
import com.bydmate.app.assistant.core.TranscriptRound
import com.bydmate.app.assistant.core.TranscriptSafetyDecision
import com.bydmate.app.assistant.core.TranscriptStageEvent
import com.bydmate.app.assistant.core.TranscriptTool
import com.bydmate.app.assistant.core.TranscriptTurn
import com.bydmate.app.assistant.core.TranscriptTts
import com.bydmate.app.ui.components.BydBackButton
import com.bydmate.app.ui.theme.BydTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug-only screen: the newest [com.bydmate.app.assistant.core.SessionTranscriptStore.MAX]
 * assistant transcript chains (newest first), each expandable into its metadata and turn
 * details (input, LLM output and reasoning, TTS lines, rounds, tool calls, Stage events,
 * safety decisions, errors and durations), with an Export JSON action per chain.
 *
 * Export state and the chain list come from [SessionTranscriptsViewModel]; the screen performs
 * no file IO itself, so recomposition only re-renders the published export result.
 *
 * In debug builds (`BuildConfig.DEBUG`) a Spike button in the header opens [HeadUnitSpikeScreen],
 * the debug-only head-unit spike of plan Section 6.2 P8-S2; release builds omit the entry.
 */
@Composable
fun SessionTranscriptsScreen(
    onBack: () -> Unit,
    viewModel: SessionTranscriptsViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val chains by viewModel.chains.collectAsStateWithLifecycle()
    val exportState by viewModel.exportState.collectAsStateWithLifecycle()
    var expandedChains by rememberSaveable { mutableStateOf(emptySet<String>()) }
    var showSpike by rememberSaveable { mutableStateOf(false) }
    // Fixed numeric patterns, independent of the system locale, so timestamps never need re-remembering.
    val timeFormat = remember { SimpleDateFormat("dd.MM HH:mm:ss", Locale.US) }
    val fullTimeFormat = remember { SimpleDateFormat("dd.MM.yyyy HH:mm:ss.SSS", Locale.US) }

    // System back closes the spike screen instead of popping the transcripts destination.
    BackHandler(enabled = BuildConfig.DEBUG && showSpike) { showSpike = false }
    if (BuildConfig.DEBUG && showSpike) {
        HeadUnitSpikeScreen(onBack = { showSpike = false })
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BydBackButton(onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.session_transcripts_title),
                color = colors.textPrimary,
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.weight(1f),
            )
            // Debug-only entry to the P8-S2 head-unit spike; release builds strip it with BuildConfig.DEBUG.
            if (BuildConfig.DEBUG) {
                TextButton(onClick = { showSpike = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(
                        text = stringResource(R.string.spike_entry_button),
                        color = colors.accentGreen,
                        fontSize = 13.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = colors.divider)
        ExportStatusBanner(state = exportState, onDismiss = viewModel::dismissExportResult)
        if (chains.isEmpty()) {
            EmptyTranscriptsState(modifier = Modifier.weight(1f).fillMaxWidth())
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 10.dp),
            ) {
                chains.forEachIndexed { chainIndex, chain ->
                    // Prefer the store-unique chainId; fall back to position for corrupt files
                    // whose decoded chains share a blank or duplicate id.
                    val headerKey = chain.chainId
                        .takeIf { id -> id.isNotBlank() && chains.count { it.chainId == id } == 1 }
                        ?: "chain-$chainIndex"
                    val expanded = chain.chainId in expandedChains
                    item(key = "c:$headerKey") {
                        TranscriptChainCard(
                            chain = chain,
                            expanded = expanded,
                            exportState = exportState,
                            timeFormat = timeFormat,
                            onToggle = {
                                expandedChains = if (expanded) {
                                    expandedChains - chain.chainId
                                } else {
                                    expandedChains + chain.chainId
                                }
                            },
                            onExport = { viewModel.export(chain.chainId) },
                        )
                    }
                    if (expanded) {
                        item(key = "d:$headerKey") {
                            ChainDetailsCard(chain = chain, fullTimeFormat = fullTimeFormat)
                        }
                        itemsIndexed(
                            items = chain.turns,
                            key = { index, _ -> "t:$headerKey:$index" },
                        ) { index, turn ->
                            TranscriptTurnSection(position = index + 1, turn = turn, timeFormat = timeFormat)
                        }
                    }
                }
            }
        }
    }
}

/** Banner under the top bar: the running export spinner or the last written path / failure reason. */
@Composable
private fun ExportStatusBanner(state: SessionTranscriptExportState, onDismiss: () -> Unit) {
    if (state is SessionTranscriptExportState.Idle) return
    val colors = BydTheme.colors
    val container = when (state) {
        is SessionTranscriptExportState.Exporting -> colors.cardSurfaceElevated
        is SessionTranscriptExportState.Exported -> colors.accentGreenBg
        is SessionTranscriptExportState.Failed -> colors.socRedBg
        SessionTranscriptExportState.Idle -> colors.cardSurfaceElevated
    }
    Card(
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = container),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (state) {
                is SessionTranscriptExportState.Exporting -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = colors.textSecondary,
                    )
                    Text(
                        text = stringResource(R.string.session_transcripts_exporting),
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                }
                is SessionTranscriptExportState.Exported -> {
                    Text(
                        text = stringResource(R.string.session_transcripts_export_done, state.path, state.bytes),
                        color = colors.textPrimary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.weight(1f),
                    )
                    ExportDismissButton(onDismiss)
                }
                is SessionTranscriptExportState.Failed -> {
                    Text(
                        text = stringResource(R.string.session_transcripts_export_failed, state.reason),
                        color = colors.textPrimary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.weight(1f),
                    )
                    ExportDismissButton(onDismiss)
                }
                SessionTranscriptExportState.Idle -> Unit
            }
        }
    }
}

@Composable
private fun ExportDismissButton(onDismiss: () -> Unit) {
    val colors = BydTheme.colors
    TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(R.string.session_transcripts_dismiss), color = colors.textSecondary, fontSize = 13.sp)
    }
}

@Composable
private fun EmptyTranscriptsState(modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    Column(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.session_transcripts_empty),
            color = colors.textSecondary,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TranscriptChainCard(
    chain: SessionTranscript,
    expanded: Boolean,
    exportState: SessionTranscriptExportState,
    timeFormat: SimpleDateFormat,
    onToggle: () -> Unit,
    onExport: () -> Unit,
) {
    val colors = BydTheme.colors
    val none = stringResource(R.string.session_transcripts_none)
    val exportingState = exportState as? SessionTranscriptExportState.Exporting
    val exporting = exportingState != null
    val exportingThisChain = exportingState?.chainId == chain.chainId
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = chainHeadline(chain, timeFormat, none),
                    color = colors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = chainSummary(chain),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.session_transcripts_collapse else R.string.session_transcripts_expand,
                        ),
                        color = colors.textSecondary,
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                TextButton(
                    onClick = onExport,
                    enabled = !exporting,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (exportingThisChain) R.string.session_transcripts_exporting else R.string.session_transcripts_export,
                        ),
                        color = if (exporting) colors.textMuted else colors.accentGreen,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChainDetailsCard(chain: SessionTranscript, fullTimeFormat: SimpleDateFormat) {
    val colors = BydTheme.colors
    val none = stringResource(R.string.session_transcripts_none)
    Card(
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChainMetadata(chain, fullTimeFormat, none)
            HorizontalDivider(color = colors.divider)
            Text(
                text = stringResource(R.string.session_transcripts_turns),
                color = colors.textPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (chain.turns.isEmpty()) {
                Text(
                    text = stringResource(R.string.session_transcripts_no_turns),
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                )
            }
        }
    }
}

@Composable
private fun chainHeadline(chain: SessionTranscript, timeFormat: SimpleDateFormat, none: String): String {
    val start = if (chain.startedWallMs > 0L) chain.startedWallMs else chain.endedWallMs
    return formatWallMs(start, timeFormat, none)
}

@Composable
private fun chainSummary(chain: SessionTranscript): String {
    val turns = stringResource(R.string.session_transcripts_turns_count, chain.turns.size)
    val status = stringResource(
        if (chain.finalized) R.string.session_transcripts_finalized else R.string.session_transcripts_active,
    )
    val parts = listOfNotNull(
        turns,
        status,
        chain.origin?.name,
        chain.transport.model?.takeIf { it.isNotBlank() },
    )
    return parts.joinToString(" · ")
}

@Composable
private fun ChainMetadata(chain: SessionTranscript, fullTimeFormat: SimpleDateFormat, none: String) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = stringResource(R.string.session_transcripts_metadata),
            color = colors.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_chain_id),
            value = chain.chainId.ifBlank { none },
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_status),
            value = stringResource(
                if (chain.finalized) R.string.session_transcripts_finalized else R.string.session_transcripts_active,
            ),
        )
        LabelValueRow(stringResource(R.string.session_transcripts_origin), chain.origin?.name ?: none, monospace = true)
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_route),
            value = chain.transport.route?.takeIf { it.isNotBlank() } ?: none,
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_model),
            value = chain.transport.model?.takeIf { it.isNotBlank() } ?: none,
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_upstream),
            value = chain.transport.upstream?.takeIf { it.isNotBlank() } ?: none,
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_started),
            value = formatWallMs(chain.startedWallMs, fullTimeFormat, none),
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_ended),
            value = formatWallMs(chain.endedWallMs, fullTimeFormat, none),
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_sessions),
            value = chain.sessionIds.filter { it.isNotBlank() }.joinToString(", ").ifBlank { none },
            monospace = true,
        )
        if (chain.compactions.isNotEmpty()) {
            LabelValueRow(
                label = stringResource(R.string.session_transcripts_compactions),
                value = chain.compactions.size.toString(),
            )
            chain.compactions.forEach { compaction ->
                CompactionLine(compaction, fullTimeFormat, none)
            }
        }
    }
}

@Composable
private fun CompactionLine(compaction: TranscriptCompaction, fullTimeFormat: SimpleDateFormat, none: String) {
    val colors = BydTheme.colors
    Text(
        text = "${formatWallMs(compaction.atMs, fullTimeFormat, none)} · ${compaction.digest}",
        color = colors.textSecondary,
        fontSize = 12.sp,
        fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun TranscriptTurnSection(position: Int, turn: TranscriptTurn, timeFormat: SimpleDateFormat) {
    val colors = BydTheme.colors
    val none = stringResource(R.string.session_transcripts_none)
    Card(
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TurnHeader(position, turn, timeFormat, none)
            turn.failure?.let { failure ->
                LabelValueRow(
                    label = stringResource(R.string.session_transcripts_failure),
                    value = failure.key,
                    monospace = true,
                    valueColor = colors.socRed,
                )
            }
            if (turn.errors.isNotEmpty()) ErrorsSection(turn.errors, timeFormat, none)
            HorizontalDivider(color = colors.divider)
            TurnInputSection(turn.input, none)
            LlmOutputSection(turn.llmOutput, none)
            TtsSection(turn.tts)
            if (turn.rounds.isNotEmpty()) RoundsSection(turn.rounds)
            if (turn.tools.isNotEmpty()) ToolsSection(turn.tools, none)
            if (turn.stageEvents.isNotEmpty()) StageEventsSection(turn.stageEvents)
            if (turn.safetyDecisions.isNotEmpty()) SafetySection(turn.safetyDecisions)
            DurationsSection(turn.durations, none)
        }
    }
}

@Composable
private fun TurnHeader(position: Int, turn: TranscriptTurn, timeFormat: SimpleDateFormat, none: String) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = stringResource(R.string.session_transcripts_turn_header, position, turn.origin.name),
            color = colors.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = stringResource(
                R.string.session_transcripts_turn_time,
                formatWallMs(turn.startedWallMs, timeFormat, none),
                formatWallMs(turn.endedWallMs, timeFormat, none),
            ),
            color = colors.textSecondary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
        turn.outcome?.takeIf { it.isNotBlank() }?.let { outcome ->
            Text(
                text = stringResource(R.string.session_transcripts_outcome_value, outcome),
                color = colors.textSecondary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (turn.turnId.isNotBlank()) {
            Text(
                text = stringResource(R.string.session_transcripts_turn_id, turn.turnId),
                color = colors.textMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (turn.redacted) RedactedNote()
    }
}

@Composable
private fun TurnInputSection(input: TranscriptInput, none: String) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_input))
        if (input.text.isBlank()) {
            Text(none, color = colors.textMuted, fontSize = 13.sp)
        } else {
            Text(input.text, color = colors.textPrimary, fontSize = 13.sp, lineHeight = 18.sp)
        }
        if (input.source.isNotBlank()) {
            LabelValueRow(stringResource(R.string.session_transcripts_input_source), input.source, monospace = true)
        }
        if (input.kind.isNotBlank()) {
            LabelValueRow(stringResource(R.string.session_transcripts_input_kind), input.kind, monospace = true)
        }
        if (input.redacted) RedactedNote()
    }
}

@Composable
private fun LlmOutputSection(output: TranscriptLlmOutput, none: String) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_llm_output))
        if (output.text.isBlank()) {
            Text(none, color = colors.textMuted, fontSize = 13.sp)
        } else {
            Text(output.text, color = colors.textPrimary, fontSize = 13.sp, lineHeight = 18.sp)
        }
        if (output.unspoken.isNotEmpty()) {
            TextLines(stringResource(R.string.session_transcripts_unspoken), output.unspoken)
        }
        if (output.reasoning.isNotEmpty()) {
            TextLines(stringResource(R.string.session_transcripts_reasoning), output.reasoning)
        }
        if (output.redacted) RedactedNote()
    }
}

@Composable
private fun TtsSection(tts: TranscriptTts) {
    val empty = tts.spoken.isEmpty() && tts.displayed.isEmpty() && !tts.redacted
    if (empty) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_tts))
        if (tts.spoken.isNotEmpty()) {
            TextLines(stringResource(R.string.session_transcripts_spoken), tts.spoken)
        }
        if (tts.displayed.isNotEmpty()) {
            TextLines(stringResource(R.string.session_transcripts_displayed), tts.displayed)
        }
        if (tts.redacted) RedactedNote()
    }
}

@Composable
private fun RoundsSection(rounds: List<TranscriptRound>) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_rounds))
        rounds.forEach { round ->
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 6.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = stringResource(R.string.session_transcripts_round_summary, round.index, round.durationMs),
                    color = colors.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                round.ttftMs?.let { ttft ->
                    Text(
                        text = stringResource(R.string.session_transcripts_round_ttft, ttft),
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Text(
                    text = stringResource(
                        R.string.session_transcripts_round_tokens,
                        round.promptTokens,
                        round.completionTokens,
                        round.cachedTokens,
                        round.metadataBytes,
                    ),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                round.finishReason?.takeIf { it.isNotBlank() }?.let { reason ->
                    Text(
                        text = stringResource(R.string.session_transcripts_round_finish, reason),
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                round.failure?.let { failure ->
                    Text(
                        text = stringResource(R.string.session_transcripts_round_failure, failure.key),
                        color = colors.socRed,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                round.httpBody?.takeIf { it.isNotBlank() }?.let { body ->
                    Text(
                        text = stringResource(R.string.session_transcripts_round_http_body, body),
                        color = colors.socRed,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolsSection(tools: List<TranscriptTool>, none: String) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_tools))
        tools.forEach { tool ->
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 6.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                val title = tool.name.ifBlank { tool.callId.ifBlank { none } }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        color = colors.textPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                    )
                    Icon(
                        imageVector = if (tool.ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                        contentDescription = stringResource(
                            if (tool.ok) R.string.session_transcripts_tool_ok else R.string.session_transcripts_tool_error,
                        ),
                        tint = if (tool.ok) colors.accentGreen else colors.socRed,
                        modifier = Modifier.size(16.dp),
                    )
                    if (tool.endsTurn) {
                        Text(
                            text = stringResource(R.string.session_transcripts_tool_ends_turn),
                            color = colors.textMuted,
                            fontSize = 11.sp,
                        )
                    }
                }
                if (tool.status.isNotBlank()) {
                    LabelValueRow(stringResource(R.string.session_transcripts_status), tool.status, monospace = true)
                }
                if (tool.callId.isNotBlank() && tool.callId != title) {
                    LabelValueRow(stringResource(R.string.session_transcripts_call_id), tool.callId, monospace = true)
                }
                if (tool.argumentsJson.isNotBlank()) {
                    LabelValueRow(
                        label = stringResource(R.string.session_transcripts_tool_arguments),
                        value = tool.argumentsJson,
                        monospace = true,
                    )
                }
                if (tool.resultJson.isNotBlank()) {
                    LabelValueRow(
                        label = stringResource(R.string.session_transcripts_tool_result),
                        value = tool.resultJson,
                        monospace = true,
                    )
                }
                tool.errorKind?.takeIf { it.isNotBlank() }?.let { errorKind ->
                    LabelValueRow(
                        label = stringResource(R.string.session_transcripts_error_kind),
                        value = errorKind,
                        monospace = true,
                        valueColor = colors.socRed,
                    )
                }
                LabelValueRow(
                    label = stringResource(R.string.session_transcripts_duration),
                    value = stringResource(R.string.session_transcripts_ms, tool.durationMs),
                    monospace = true,
                )
                if (tool.redacted) RedactedNote()
            }
        }
    }
}

@Composable
private fun StageEventsSection(events: List<TranscriptStageEvent>) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_stage_events))
        events.forEach { event ->
            val at = stringResource(R.string.session_transcripts_stage_event, event.type.name, event.atMs)
            val latency = event.enqueueToAudioMs?.let { stringResource(R.string.session_transcripts_enqueue_to_audio, it) }
            val card = event.cardId.takeIf { it.isNotBlank() }?.let { stringResource(R.string.session_transcripts_card, it) }
            val kind = event.kind?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.session_transcripts_kind, it) }
            Text(
                text = listOfNotNull(at, latency, card, kind).joinToString(" · "),
                color = colors.textSecondary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun SafetySection(decisions: List<TranscriptSafetyDecision>) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_safety))
        decisions.forEach { decision ->
            val parts = listOf(decision.kind, decision.subject, decision.decision).filter { it.isNotBlank() }
            Text(
                text = parts.joinToString(" · "),
                color = colors.textSecondary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun ErrorsSection(errors: List<TranscriptError>, timeFormat: SimpleDateFormat, none: String) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_errors), colors.socRed)
        errors.forEach { error ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val head = listOfNotNull(
                    formatWallMs(error.atMs, timeFormat, none),
                    error.kind.takeIf { it.isNotBlank() },
                    error.failure?.key,
                    error.errorKind?.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                Text(
                    text = head,
                    color = colors.socRed,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                if (error.message.isNotBlank()) {
                    Text(
                        text = error.message,
                        color = colors.socRed,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                }
                if (error.redacted) RedactedNote()
            }
        }
    }
}

@Composable
private fun DurationsSection(durations: TranscriptDurations, none: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        SectionLabel(stringResource(R.string.session_transcripts_durations))
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_input_to_text),
            value = durationValue(durations.inputToFirstTextMs, none),
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_first_audio),
            value = durationValue(durations.firstAudioMs, none),
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_tool_ms),
            value = durationValue(durations.toolMs, none),
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_total_ms),
            value = durationValue(durations.totalMs, none),
            monospace = true,
        )
        LabelValueRow(
            label = stringResource(R.string.session_transcripts_first_audio_latency),
            value = durationValue(durations.firstAudioLatencyMs, none),
            monospace = true,
        )
    }
}

@Composable
private fun durationValue(valueMs: Long?, none: String): String =
    if (valueMs == null) none else stringResource(R.string.session_transcripts_ms, valueMs)

@Composable
private fun TextLines(label: String, lines: List<String>) {
    val colors = BydTheme.colors
    val shown = lines.filter { it.isNotBlank() }
    if (shown.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = label, color = colors.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        shown.forEach { line ->
            Text(text = line, color = colors.textSecondary, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun SectionLabel(text: String, color: Color = BydTheme.colors.textSecondary) {
    Text(text = text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun LabelValueRow(
    label: String,
    value: String,
    monospace: Boolean = false,
    valueColor: Color = BydTheme.colors.textPrimary,
) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(text = label, color = colors.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(
            text = value,
            color = valueColor,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
        )
    }
}

@Composable
private fun RedactedNote() {
    val colors = BydTheme.colors
    Text(
        text = stringResource(R.string.session_transcripts_redacted),
        color = colors.accentOrange,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
    )
}

/** Formats [wallMs] with [format], or returns [placeholder] for the unknown (0) timestamp. */
private fun formatWallMs(wallMs: Long, format: SimpleDateFormat, placeholder: String): String =
    if (wallMs > 0L) format.format(Date(wallMs)) else placeholder
