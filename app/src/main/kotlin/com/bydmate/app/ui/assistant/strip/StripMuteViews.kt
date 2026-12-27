package com.bydmate.app.ui.assistant.strip

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.ui.assistant.CardButton
import com.bydmate.app.ui.assistant.CardButtonStyle
import com.bydmate.app.ui.assistant.CardDimens
import com.bydmate.app.ui.assistant.CardType
import com.bydmate.app.ui.assistant.cardOutline
import com.bydmate.app.ui.theme.BydTheme

private val MUTE_ICON_SIZE = 32.dp

/** Measures of the split button; [Inner] and [InnerPressed] are the corners where the parts meet. */
private object SplitDimens {
    val Gap = 2.dp
    val Outer = CardDimens.MinTargetHeight / 2
    val Inner = 6.dp
    val InnerPressed = 16.dp
    val WordPaddingStart = 20.dp
    val WordPaddingEnd = 16.dp
}

/** Stiffness of the shape change, without bounce, as in Material 3. */
private const val SHAPE_STIFFNESS = 1600f
private const val HALF_TURN = 180f
private const val OPTICAL_SHIFT = 0.11f

/** Taps of the mute control, bound by the window to the presentation they were drawn for. */
internal class StripMuteActions(
    val onPanelToggle: () -> Unit,
    val onScopeSelect: (MuteScope) -> Unit,
    val onMute: (MuteScope, MuteDuration) -> Unit,
)

/**
 * The split mute button in the Material 3 shape: two filled parts with a small gap, round on the
 * outside and nearly square where they meet. The main part mutes this chat for the trip, the arrow
 * part opens or closes the panel and is a full circle while the panel is open. Both parts are at
 * least 76 dp in each direction.
 *
 * Material 3 has no 76 dp size, so the inner corners lie between its 56 dp and 96 dp sizes. The
 * library's own split button needs a newer Compose than the app uses.
 *
 * @param isWordShown False on a narrow strip: the main part keeps its icon and description only.
 * @param isArrowUp Direction of the arrow: towards where the panel opens, reversed while open.
 */
@Composable
internal fun StripMuteButton(
    labels: StripMuteLabels,
    isWordShown: Boolean,
    isPanelOpen: Boolean,
    isArrowUp: Boolean,
    actions: StripMuteActions,
) {
    val ink = BydTheme.colors.textPrimary
    Row(
        horizontalArrangement = Arrangement.spacedBy(SplitDimens.Gap),
        modifier = Modifier.height(CardDimens.MinTargetHeight),
    ) {
        SplitPart(
            description = labels.tripDescription,
            onClick = { actions.onMute(MuteScope.CHAT, MuteDuration.TRIP) },
            shapeOf = { inner -> RoundedCornerShape(SplitDimens.Outer, inner, inner, SplitDimens.Outer) },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CardDimens.RowGap),
                modifier = if (isWordShown) {
                    Modifier.padding(start = SplitDimens.WordPaddingStart, end = SplitDimens.WordPaddingEnd)
                } else {
                    Modifier
                },
            ) {
                Icon(
                    imageVector = Icons.Outlined.NotificationsOff,
                    contentDescription = null,
                    tint = ink,
                    modifier = Modifier.size(MUTE_ICON_SIZE),
                )
                if (isWordShown) {
                    Text(text = labels.trip, style = CardType.Button, color = ink, maxLines = 1)
                }
            }
        }
        val rotation by animateFloatAsState(if (isArrowUp) HALF_TURN else 0f, label = "mute-arrow")
        SplitPart(
            description = if (isPanelOpen) labels.closePanelDescription else labels.openPanelDescription,
            onClick = actions.onPanelToggle,
            isRound = isPanelOpen,
            shapeOf = { inner -> RoundedCornerShape(inner, SplitDimens.Outer, SplitDimens.Outer, inner) },
        ) { inner ->
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowDown,
                contentDescription = null,
                tint = ink,
                modifier = Modifier
                    // The round side looks lighter, so the arrow sits a little towards the other one.
                    .offset(x = (inner - SplitDimens.Outer) * OPTICAL_SHIFT)
                    .size(MUTE_ICON_SIZE)
                    .graphicsLayer { rotationZ = rotation },
            )
        }
    }
}

/**
 * One part of the split button. Its inner corners grow while pressed and are fully round when
 * [isRound]; [shapeOf] places them on the side of the other part.
 */
@Composable
private fun SplitPart(
    description: String,
    onClick: () -> Unit,
    shapeOf: (Dp) -> Shape,
    isRound: Boolean = false,
    content: @Composable (inner: Dp) -> Unit,
) {
    val colors = BydTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val inner by animateDpAsState(
        targetValue = when {
            isRound -> SplitDimens.Outer
            pressed -> SplitDimens.InnerPressed
            else -> SplitDimens.Inner
        },
        animationSpec = spring(stiffness = SHAPE_STIFFNESS),
        label = "mute-corner",
    )
    val shape = shapeOf(inner)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxHeight()
            .widthIn(min = CardDimens.MinButtonWidth)
            .background(colors.cardBorder, shape)
            .background(if (pressed) colors.accentGreenBg else Color.Transparent, shape)
            .cardOutline(if (focused) CardDimens.FocusStroke else 0.dp, colors.accentGreen, shape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
    ) {
        content(inner)
    }
}
/**
 * The open mute panel: the who switch ([chatName] or everyone) above one row of four duration
 * tiles, with a divider on the side that faces the strip.
 *
 * @param scope The chosen side of the switch.
 * @param isAboveStrip True when the strip sits at the bottom of the screen and the panel opens upwards.
 */
@Composable
internal fun StripMutePanel(
    labels: StripMuteLabels,
    chatName: String,
    scope: MuteScope,
    isAboveStrip: Boolean,
    actions: StripMuteActions,
) {
    // The chat's trip mute is the split button's main part, so the chat tiles leave it out.
    val durations = when (scope) {
        MuteScope.CHAT -> MuteDuration.FOR_CHAT - MuteDuration.TRIP
        MuteScope.EVERYONE -> MuteDuration.FOR_EVERYONE
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        if (!isAboveStrip) PanelDivider()
        Column(
            verticalArrangement = Arrangement.spacedBy(CardDimens.RowGap),
            modifier = Modifier.padding(CardDimens.SectionGap),
        ) {
            PanelRow {
                ScopeSegment(chatName, scope == MuteScope.CHAT) { actions.onScopeSelect(MuteScope.CHAT) }
                ScopeSegment(labels.everyone, scope == MuteScope.EVERYONE) { actions.onScopeSelect(MuteScope.EVERYONE) }
            }
            PanelRow {
                durations.forEach { duration ->
                    CardButton(
                        label = labels.durations.getValue(duration),
                        style = CardButtonStyle.SECONDARY,
                        onClick = { actions.onMute(scope, duration) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                }
            }
        }
        if (isAboveStrip) PanelDivider()
    }
}

/** Equal-height row of panel targets. */
@Composable
private fun PanelRow(content: @Composable RowScope.() -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(CardDimens.RowGap),
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        content = content,
    )
}

/** One half of the who switch; the chosen half takes the accent fill. */
@Composable
private fun RowScope.ScopeSegment(label: String, isSelected: Boolean, onClick: () -> Unit) {
    CardButton(
        label = label,
        style = if (isSelected) CardButtonStyle.PRIMARY else CardButtonStyle.SECONDARY,
        onClick = onClick,
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .semantics { selected = isSelected },
    )
}

@Composable
private fun PanelDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(CardDimens.BorderWidth)
            .background(BydTheme.colors.cardBorder),
    )
}
