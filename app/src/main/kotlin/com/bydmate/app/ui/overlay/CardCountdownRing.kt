package com.bydmate.app.ui.overlay

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.ui.theme.BydTheme

/**
 * The 48 dp dismiss control shared by overlays whose lifetime is bounded by a TTL: a "✕" inside a
 * progress ring that empties linearly over [ttlMs].
 *
 * [ringKey] identifies one emission/session. A new key restarts the ring; a recomposition that
 * keeps the same key (for example after the overlay is re-anchored) does not, so dragging the
 * assistant pill never resets the countdown. Colours come from [BydTheme] only.
 */
@Composable
internal fun CountdownCloseButton(
    ringKey: Any,
    ttlMs: Long,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val progress = remember(ringKey, ttlMs) { Animatable(1f) }
    LaunchedEffect(ringKey, ttlMs) {
        val totalNanos = ttlMs.coerceAtLeast(1L).coerceAtMost(MAX_TTL_MS) * 1_000_000L
        val start = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val elapsed = now - start
            progress.snapTo((1f - elapsed.toFloat() / totalNanos.toFloat()).coerceIn(0f, 1f))
            if (elapsed >= totalNanos) break
        }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(48.dp)
            .clickable(role = Role.Button) { onClick() }
            .semantics { this.contentDescription = contentDescription },
    ) {
        Canvas(modifier = Modifier.size(30.dp)) {
            val strokeWidth = 2.dp.toPx()
            val inset = strokeWidth / 2f
            val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
            val topLeft = Offset(inset, inset)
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
                sweepAngle = 360f * progress.value,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
        }
        Text(
            text = "✕",
            fontSize = 15.sp,
            color = colors.textSecondary,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

// Wall-clock cap keeps the Float conversion in a sane range for absurd ttl values.
private const val MAX_TTL_MS = 7L * 24 * 60 * 60 * 1_000L
