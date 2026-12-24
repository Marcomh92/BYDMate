package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.ui.theme.BydTheme

/** Elevated card that groups the rows of one Assistant v3 settings section. */
@Composable
internal fun AssistantV3Card(content: @Composable ColumnScope.() -> Unit) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp), content = content)
    }
}

/**
 * Status row of one phone capability from the last reported snapshot (`link_caps` and
 * `link_permissions`, AV-22): green when the phone reports the capability ready, orange with the
 * reason otherwise. [capability] is a `ContractNames.CAP_*` name.
 */
@Composable
internal fun PhoneCapabilityStatusRow(
    title: String,
    capability: String,
    capabilities: LinkCapabilities,
    linkState: LinkState,
) {
    val ready = linkState !is LinkState.Unpaired && capabilities.isReady(capability)
    val description = when {
        linkState is LinkState.Unpaired -> stringResource(R.string.settings_v3_capability_unpaired)
        !capabilities.hasState -> stringResource(R.string.settings_v3_capability_unknown)
        ready -> stringResource(R.string.settings_v3_capability_ready)
        capabilities.stateOf(capability) == LinkCapabilityStatus.NEEDS_PERMISSION ->
            stringResource(R.string.settings_v3_capability_needs_permission)
        capabilities.stateOf(capability) == LinkCapabilityStatus.UNSUPPORTED ->
            stringResource(R.string.settings_v3_capability_unsupported)
        else -> stringResource(R.string.settings_v3_capability_unavailable)
    }
    SettingStatusRow(title = title, description = description, ok = ready)
}
