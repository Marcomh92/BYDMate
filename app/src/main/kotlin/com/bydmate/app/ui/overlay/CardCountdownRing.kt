package com.bydmate.app.ui.overlay

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.ui.theme.BydTheme

/**
 * The 64 dp pause toggle beside [CardCloseRing]: a pause glyph while the countdown runs and an
 * accent play glyph once the driver paused it ([isPaused]). Pressed and focused looks match the
 * close ring.
 */
@Composable
internal fun CardPauseButton(
    isPaused: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(64.dp)
            .then(if (focused) Modifier.border(3.dp, colors.accentGreen, CircleShape) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .then(if (pressed) Modifier.background(colors.accentGreenBg, CircleShape) else Modifier),
        ) {
            Icon(
                imageVector = if (isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                contentDescription = null,
                tint = if (isPaused) colors.accentGreen else colors.textSecondary,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/**
 * The 64 dp dismiss target of an assistant v3 card: a 22 sp close glyph inside a 48 dp progress
 * ring whose filled arc starts at 12 o'clock and grows clockwise as [progress] goes from 0 to 1,
 * so the ring drains counter-clockwise from 12 o'clock as [progress] falls from 1 to 0.
 *
 * Purely presentational: [progress] is read in the draw phase, so the card window's countdown
 * ticker redraws only the ring and never recomposes the card; reaching 0 does nothing here (the
 * Stage owns expiry). Tapping invokes [onClick]; while pressed the ring shows a tinted fill, and
 * while focused it shows a 3 dp accent outline. Colours come from [BydTheme] only.
 */
@Composable
internal fun CardCloseRing(
    progress: () -> Float,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(64.dp)
            .then(if (focused) Modifier.border(3.dp, colors.accentGreen, CircleShape) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
    ) {
        Canvas(modifier = Modifier.size(48.dp)) {
            val strokeWidth = 3.dp.toPx()
            val inset = strokeWidth / 2f
            val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
            val topLeft = Offset(inset, inset)
            val clamped = progress().coerceIn(0f, 1f)
            if (pressed) {
                drawCircle(color = colors.accentGreenBg)
            }
            drawArc(
                color = colors.barTrack,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
            drawArc(
                color = colors.accentGreen,
                startAngle = -90f,
                sweepAngle = 360f * clamped,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
        }
        Text(
            text = "✕",
            fontSize = 22.sp,
            lineHeight = 28.sp,
            fontWeight = FontWeight.Medium,
            color = colors.textSecondary,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}
