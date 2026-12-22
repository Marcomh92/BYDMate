package com.bydmate.app.ui.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.BorderStroke
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.components.bydSwitchColors
import com.bydmate.app.ui.theme.BydTheme
import kotlin.math.roundToInt

/** Button styles for [SettingActionRow]. */
enum class SettingButtonStyle { Primary, Secondary, Warning }

/** Below this width slider, chip and action rows stack their label above the control/buttons. */
private val COMPACT_ROW_BREAKPOINT = 480.dp

/** Title (14sp Medium) + optional description (12sp) column shared by all rows. */
@Composable
private fun RowLabel(
    title: String,
    description: String?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onHelp: (() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    Column(modifier = modifier.padding(end = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                color = if (enabled) colors.textPrimary else colors.textMuted,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            // Optional "?" next to the title (not the switch) — the badge explains the feature.
            if (onHelp != null) SettingHelpBadge(onHelp)
        }
        if (description != null) {
            Text(
                text = description,
                color = if (enabled) colors.textSecondary else colors.textMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** Row "title + hint + Switch". The whole row toggles. */
@Composable
fun SettingToggleRow(
    title: String,
    description: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    onHelp: (() -> Unit)? = null,
    // Names the toggle in the trace; the title is translated text and never goes there.
    traceId: String? = null,
) {
    val onChange: (Boolean) -> Unit = { on ->
        if (traceId != null) Trace.event(TraceArea.USER, "toggle", "id" to traceId, "on" to on)
        onCheckedChange(on)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowLabel(title, description, enabled, Modifier.weight(1f), onHelp)
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = bydSwitchColors(),
        )
    }
}

/** Row "title + one line", nothing to press: a setting this car cannot use, said as a fact. */
@Composable
fun SettingInfoRow(title: String, description: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowLabel(title, description, enabled = true, Modifier.weight(1f))
    }
}

/**
 * Row "title + hint + slider with value label".
 *
 * At 480dp and wider the label, 280dp slider and value label sit on one line. Below 480dp the
 * label and value share the top line and the slider spans the full row width.
 */
@Composable
fun SettingSliderRow(
    title: String,
    description: String? = null,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    valueLabel: String,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    // Below the width of the wide row the fixed 280dp slider would squeeze the label to zero
    // width and wrap every character; stack the label above a full-width slider instead.
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 10.dp),
    ) {
        if (maxWidth < COMPACT_ROW_BREAKPOINT) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RowLabel(title, description, enabled, Modifier.weight(1f))
                    SliderValueLabel(text = valueLabel, enabled = enabled)
                }
                SettingSliderControl(
                    value = value,
                    onValueChange = onValueChange,
                    valueRange = valueRange,
                    steps = steps,
                    enabled = enabled,
                    onValueChangeFinished = onValueChangeFinished,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowLabel(title, description, enabled, Modifier.weight(1f))
                SettingSliderControl(
                    value = value,
                    onValueChange = onValueChange,
                    valueRange = valueRange,
                    steps = steps,
                    enabled = enabled,
                    onValueChangeFinished = onValueChangeFinished,
                    modifier = Modifier.width(280.dp),
                )
                SliderValueLabel(text = valueLabel, enabled = enabled)
            }
        }
    }
}

/**
 * Row "title + hint + slider with a manual-entry value field".
 *
 * Draws [SettingSliderRow] and a digits-only [SettingsTextField] underneath, sharing one value:
 * dragging the slider, pressing the keyboard Done action or leaving the field commits through
 * [onCommit] when the committed value differs from [value]. Number text outside [valueRange]
 * shows [rangeError] and snaps to the clamped value; empty or unparseable text silently restores
 * the current value. [steps] is Compose `Slider`'s interior-value count (intervals − 1) and
 * [valueRange] must be non-empty with [value] inside it. [valueLabel] is composable so callers
 * can format it with string resources.
 */
@Composable
fun SettingSliderWithFieldRow(
    title: String,
    description: String? = null,
    value: Int,
    onCommit: (Int) -> Unit,
    valueRange: IntRange,
    valueLabel: @Composable (Int) -> String,
    steps: Int,
    fieldLabel: String,
    rangeError: String,
    enabled: Boolean = true,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var draft by remember(value) { mutableStateOf(value) }
    var fieldText by remember(value) { mutableStateOf(value.toString()) }
    var fieldFocused by remember { mutableStateOf(false) }
    val commitField = {
        val parsed = fieldText.trim().toIntOrNull()
        if (parsed == null) {
            // Empty or over-long input is not a range violation: restore the current value.
            fieldText = value.toString()
            draft = value
        } else {
            val clamped = parsed.coerceIn(valueRange.first, valueRange.last)
            if (parsed != clamped) {
                Toast.makeText(context, rangeError, Toast.LENGTH_SHORT).show()
            }
            fieldText = clamped.toString()
            draft = clamped
            if (clamped != value) onCommit(clamped)
        }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        SettingSliderRow(
            title = title,
            description = description,
            value = draft.toFloat(),
            onValueChange = {
                val next = it.roundToInt().coerceIn(valueRange.first, valueRange.last)
                draft = next
                fieldText = next.toString()
            },
            valueRange = valueRange.first.toFloat()..valueRange.last.toFloat(),
            valueLabel = valueLabel(draft),
            steps = steps,
            enabled = enabled,
            onValueChangeFinished = { if (draft != value) onCommit(draft) },
        )
        SettingsTextField(
            label = fieldLabel,
            value = fieldText,
            onValueChange = { fieldText = it.filter(Char::isDigit) },
            keyboardType = KeyboardType.Number,
            enabled = enabled,
            onImeAction = {
                commitField()
                // Done already committed; clear the flag so the blur handler does not commit twice.
                fieldFocused = false
                focusManager.clearFocus()
            },
            modifier = Modifier
                .padding(bottom = 10.dp)
                .onFocusChanged { state ->
                    if (fieldFocused && !state.isFocused) commitField()
                    fieldFocused = state.isFocused
                },
        )
    }
}

@Composable
private fun SettingSliderControl(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean,
    onValueChangeFinished: (() -> Unit)?,
    modifier: Modifier,
) {
    val colors = BydTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        steps = steps,
        enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
        colors = SliderDefaults.colors(
            thumbColor = colors.accentGreen,
            activeTrackColor = colors.accentGreen,
            inactiveTrackColor = colors.cardBorder,
        ),
        interactionSource = interactionSource,
        modifier = modifier.then(
            if (focused) Modifier.border(2.dp, colors.accentGreen, RoundedCornerShape(8.dp)) else Modifier,
        ),
    )
}

@Composable
private fun SliderValueLabel(text: String, enabled: Boolean) {
    val colors = BydTheme.colors
    Text(
        text = text,
        color = if (enabled) colors.accentGreen else colors.textMuted,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.End,
        modifier = Modifier.widthIn(min = 64.dp),
    )
}

/**
 * Row "title + hint + one or two buttons on the right".
 *
 * At 480dp and wider the buttons sit on the right. Below 480dp the label and hint sit above an
 * end-aligned button row so the label is not squeezed into a one-character column.
 */
@Composable
fun SettingActionRow(
    title: String,
    description: String? = null,
    buttonLabel: String,
    onClick: () -> Unit,
    style: SettingButtonStyle = SettingButtonStyle.Secondary,
    enabled: Boolean = true,
    secondButtonLabel: String? = null,
    onSecondClick: (() -> Unit)? = null,
    secondButtonEnabled: Boolean = enabled,
    onHelp: (() -> Unit)? = null,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 10.dp),
    ) {
        if (maxWidth < COMPACT_ROW_BREAKPOINT) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RowLabel(title, description, enabled, Modifier.fillMaxWidth(), onHelp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingActionButtons(
                        buttonLabel = buttonLabel,
                        onClick = onClick,
                        style = style,
                        enabled = enabled,
                        secondButtonLabel = secondButtonLabel,
                        onSecondClick = onSecondClick,
                        secondButtonEnabled = secondButtonEnabled,
                        compact = true,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RowLabel(title, description, enabled, Modifier.weight(1f), onHelp)
                SettingActionButtons(
                    buttonLabel = buttonLabel,
                    onClick = onClick,
                    style = style,
                    enabled = enabled,
                    secondButtonLabel = secondButtonLabel,
                    onSecondClick = onSecondClick,
                    secondButtonEnabled = secondButtonEnabled,
                    compact = false,
                )
            }
        }
    }
}

@Composable
private fun SettingActionButtons(
    buttonLabel: String,
    onClick: () -> Unit,
    style: SettingButtonStyle,
    enabled: Boolean,
    secondButtonLabel: String?,
    onSecondClick: (() -> Unit)?,
    secondButtonEnabled: Boolean,
    compact: Boolean,
) {
    if (secondButtonLabel != null && onSecondClick != null) {
        SettingRowButton(secondButtonLabel, onSecondClick, SettingButtonStyle.Secondary, secondButtonEnabled, compact)
        Spacer(modifier = Modifier.width(8.dp))
    }
    SettingRowButton(buttonLabel, onClick, style, enabled, compact)
}

@Composable
private fun SettingRowButton(
    label: String,
    onClick: () -> Unit,
    style: SettingButtonStyle,
    enabled: Boolean,
    compact: Boolean = false,
) {
    val colors = BydTheme.colors
    val contentPadding = if (compact) PaddingValues(horizontal = 12.dp) else ButtonDefaults.ContentPadding
    when (style) {
        SettingButtonStyle.Primary -> Button(
            onClick = onClick,
            enabled = enabled,
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.accentGreen,
                contentColor = colors.onAccent,
            ),
            contentPadding = contentPadding,
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        SettingButtonStyle.Secondary -> Button(
            onClick = onClick,
            enabled = enabled,
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.cardSurfaceElevated,
                contentColor = colors.textPrimary,
            ),
            border = BorderStroke(1.dp, colors.cardBorder),
            contentPadding = contentPadding,
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        SettingButtonStyle.Warning -> OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.accentOrange),
            border = BorderStroke(1.dp, colors.accentOrange.copy(alpha = 0.45f)),
            contentPadding = contentPadding,
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

/** Row "title + hint + current value with chevron", opens a dialog/picker. */
@Composable
fun SettingValueRow(
    title: String,
    description: String? = null,
    value: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowLabel(title, description, enabled, Modifier.weight(1f))
        Text(
            text = value,
            color = if (enabled) colors.accentGreen else colors.textMuted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = "›",
            color = colors.textMuted,
            fontSize = 18.sp,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/**
 * Row "title + hint + UnitChip group".
 *
 * At 480dp and wider the chips sit on the right and scroll horizontally when long. Below 480dp
 * the label and hint sit above the chip group, which wraps across lines.
 */
@Composable
fun SettingChipRow(
    title: String,
    description: String? = null,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    enabled: Boolean = true,
    onHelp: (() -> Unit)? = null,
    selectedLabelColor: Color = BydTheme.colors.onAccent,
) {
    // Same narrow-width rule as SettingSliderRow: the chip group needs its own line so the
    // label is not squeezed into a one-character column.
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 10.dp),
    ) {
        if (maxWidth < COMPACT_ROW_BREAKPOINT) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RowLabel(title, description, enabled, Modifier.weight(1f))
                    if (onHelp != null) SettingHelpBadge(onHelp)
                }
                Spacer(modifier = Modifier.height(4.dp))
                SettingChipOptions(
                    options = options,
                    selectedIndex = selectedIndex,
                    onSelect = onSelect,
                    enabled = enabled,
                    selectedLabelColor = selectedLabelColor,
                    wrap = true,
                )
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RowLabel(title, description, enabled, Modifier.weight(1f))
                if (onHelp != null) SettingHelpBadge(onHelp)
                SettingChipOptions(
                    options = options,
                    selectedIndex = selectedIndex,
                    onSelect = onSelect,
                    enabled = enabled,
                    selectedLabelColor = selectedLabelColor,
                    wrap = false,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingChipOptions(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    enabled: Boolean,
    selectedLabelColor: Color,
    wrap: Boolean,
) {
    if (wrap) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SettingChipItems(options, selectedIndex, onSelect, enabled, selectedLabelColor)
        }
        return
    }
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SettingChipItems(options, selectedIndex, onSelect, enabled, selectedLabelColor)
    }
}

@Composable
private fun SettingChipItems(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    enabled: Boolean,
    selectedLabelColor: Color,
) {
    options.forEachIndexed { index, label ->
        UnitChip(
            label = label,
            selected = index == selectedIndex,
            onClick = { if (enabled) onSelect(index) },
            selectedLabelColor = selectedLabelColor,
        )
    }
}

/** Small "?" badge that toggles an explanatory SettingHint below the row (BatteryHealthDialog idiom). */
@Composable
fun SettingHelpBadge(onClick: () -> Unit) {
    val colors = BydTheme.colors
    val source = remember { MutableInteractionSource() }
    // A vector icon sized in dp inside a 48 dp touch target so it stays easy to tap while driving.
    Box(
        modifier = Modifier
            .size(48.dp)
            .clickable(indication = null, interactionSource = source, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.AutoMirrored.Outlined.HelpOutline,
            contentDescription = stringResource(R.string.help_badge_content_description),
            tint = colors.textMuted,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** Row with a green/orange status dot + optional button on the right. */
@Composable
fun SettingStatusRow(
    title: String,
    description: String? = null,
    ok: Boolean,
    buttonLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(if (ok) colors.accentGreen else colors.accentOrange, CircleShape),
        )
        Spacer(modifier = Modifier.width(10.dp))
        RowLabel(title, description, enabled = true, Modifier.weight(1f))
        if (buttonLabel != null && onClick != null) {
            SettingRowButton(buttonLabel, onClick, SettingButtonStyle.Secondary, enabled = true)
        }
    }
}

/** Multi-line hint inside a card; [color] defaults to the muted body token. */
@Composable
fun SettingHint(text: String, color: Color = BydTheme.colors.textMuted) {
    Text(
        text = text,
        color = color,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    )
}

/** Thin divider between rows inside a settings card. */
@Composable
fun SettingDivider() {
    val colors = BydTheme.colors
    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.55f), thickness = 1.dp)
}

/** Small uppercase caption that groups rows inside a card. */
@Composable
fun SettingSubhead(text: String) {
    val colors = BydTheme.colors
    Text(
        text = text.uppercase(),
        color = colors.textMuted,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
    )
}

/**
 * Card whose body opens on a tap on the header. The header carries the feature's main switch —
 * Switch consumes its own clicks, so toggling the feature does not expand the card. The expanded
 * state is intentionally not persisted: every card opens collapsed.
 */
@Composable
fun SettingCollapsibleCard(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = BydTheme.colors
    var expanded by remember { mutableStateOf(false) }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { expanded = !expanded }
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = title,
                        color = colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier
                            .padding(start = 2.dp)
                            .size(18.dp)
                            .rotate(if (expanded) 90f else 0f),
                    )
                }
                Text(
                    text = subtitle,
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = bydSwitchColors(),
            )
        }
        if (expanded) {
            SettingDivider()
            Column(
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun UnitChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    selectedLabelColor: Color = BydTheme.colors.onAccent,
) {
    val colors = BydTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val focusBorderColor = if (selected) colors.onAccent else colors.accentGreen
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(text = label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        },
        modifier = Modifier.then(
            if (focused) Modifier.border(2.dp, focusBorderColor, RoundedCornerShape(8.dp)) else Modifier,
        ),
        shape = RoundedCornerShape(8.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = colors.accentGreen,
            selectedLabelColor = selectedLabelColor,
            containerColor = colors.cardSurfaceElevated,
            labelColor = colors.textSecondary
        ),
        border = FilterChipDefaults.filterChipBorder(
            borderColor = Color.Transparent,
            selectedBorderColor = Color.Transparent,
            enabled = true,
            selected = selected
        ),
        interactionSource = interactionSource,
    )
}
