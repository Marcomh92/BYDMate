package com.bydmate.app.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BydTheme

/** The two views of the Automations screen: existing rules and the Reminders tab (Section 4.5.9). */
internal enum class AutomationTab { RULES, REMINDERS }

/** The tab switch at the top of the Automations screen; each tab is a 48dp touch target. */
@Composable
internal fun AutomationTabBar(
    selected: AutomationTab,
    onSelect: (AutomationTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier.border(1.5.dp, colors.cardBorder, shape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AutomationTabCell(
            label = stringResource(R.string.assistant_v3_reminders_ui_tab_rules),
            selected = selected == AutomationTab.RULES,
            shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp),
        ) { onSelect(AutomationTab.RULES) }
        Box(Modifier.width(1.5.dp).height(40.dp).background(colors.cardBorder))
        AutomationTabCell(
            label = stringResource(R.string.assistant_v3_reminders_ui_tab_reminders),
            selected = selected == AutomationTab.REMINDERS,
            shape = RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp),
        ) { onSelect(AutomationTab.REMINDERS) }
    }
}

@Composable
private fun AutomationTabCell(
    label: String,
    selected: Boolean,
    shape: Shape,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .background(if (selected) colors.accentGreenBg else Color.Transparent, shape)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) colors.accentGreen else colors.textSecondary,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
