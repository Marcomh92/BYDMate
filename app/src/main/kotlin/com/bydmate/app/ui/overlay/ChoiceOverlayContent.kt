package com.bydmate.app.ui.overlay

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.ui.theme.BydTheme

/**
 * The visible "pick one" card: a numbered list in the same order the assistant reads it out.
 *
 * Numbers are the point of the design — the user must be able to say "the first one" and see which
 * row that is. Labels stay on one line each so five options still fit over a navigation screen; the
 * secondary line carries the differentiator (detour, distance, number type).
 *
 * Every target is at least 48 dp: this card is used while driving, and the ✕ is the only way to
 * dismiss it by touch. Rows and the dismiss control carry a button role and a spoken label, since a
 * bare glyph is invisible to the accessibility layer.
 */
@Composable
internal fun ChoiceOverlayContent(
    session: ChoiceSession?,
    onPick: (ChoiceOption) -> Unit,
    onCancel: () -> Unit,
) {
    val current = session ?: return
    val colors = BydTheme.colors
    val cancelLabel = stringResource(R.string.voice_choice_cancel)

    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier
            .widthIn(max = 420.dp)
            .background(colors.cardSurface, RoundedCornerShape(16.dp))
            .border(1.dp, colors.cardBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        current.title?.takeIf { it.isNotBlank() }?.let { title ->
            Text(
                text = title,
                fontSize = 12.sp,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
            )
        }
        current.options.forEachIndexed { index, option ->
            ChoiceRow(
                number = index + 1,
                option = option,
                onClick = { onPick(option) },
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.End)
                .size(48.dp)
                .clickable(role = Role.Button, onClickLabel = cancelLabel) { onCancel() }
                .semantics { contentDescription = cancelLabel },
        ) {
            Text(
                text = "✕",
                fontSize = 15.sp,
                color = colors.textMuted,
            )
        }
    }
}

@Composable
private fun ChoiceRow(number: Int, option: ChoiceOption, onClick: () -> Unit) {
    val colors = BydTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 7.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(24.dp)
                .background(colors.accentGreen, CircleShape),
        ) {
            Text(
                text = number.toString(),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onAccent,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.widthIn(max = 340.dp)) {
            Text(
                text = option.label,
                fontSize = 15.sp,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            option.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                Text(
                    text = detail,
                    fontSize = 12.sp,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
