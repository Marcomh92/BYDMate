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
import com.bydmate.app.phonelink.LinkErrorReason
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
 * Whether the phone's persisted capability snapshot grants [capability] and a phone is paired.
 * Phone-dependent settings stay editable while the link reconnects as long as the last report
 * granted the capability; an unpaired or ungranted phone disables them with a reason.
 */
internal fun phoneCapabilityReady(
    linkState: LinkState,
    capabilities: LinkCapabilities,
    capability: String,
): Boolean = linkState !is LinkState.Unpaired &&
    capabilities.hasState &&
    capabilities.isReady(capability)

/**
 * Driver-facing status of [capability] for the app language: an unpaired phone, an unknown
 * snapshot, a missing permission, a capability switched off on the phone, an unsupported
 * capability, a disconnected/connecting link or a link error each read differently. Only a
 * connected ready link reads as granted.
 */
@Composable
internal fun phoneCapabilityReason(
    linkState: LinkState,
    capabilities: LinkCapabilities,
    capability: String,
): String = when {
    linkState is LinkState.Unpaired -> stringResource(R.string.settings_v3_capability_unpaired)
    !capabilities.hasState -> stringResource(R.string.settings_v3_capability_unknown)
    capabilities.stateOf(capability) == LinkCapabilityStatus.NEEDS_PERMISSION ->
        stringResource(R.string.settings_v3_capability_needs_permission)
    capabilities.stateOf(capability) == LinkCapabilityStatus.DISABLED ->
        stringResource(R.string.settings_v3_capability_disabled)
    capabilities.stateOf(capability) == LinkCapabilityStatus.UNSUPPORTED ->
        stringResource(R.string.settings_v3_capability_unsupported)
    !capabilities.isReady(capability) -> stringResource(R.string.settings_v3_capability_unavailable)
    linkState is LinkState.Disconnected -> stringResource(R.string.settings_phonelink_state_disconnected)
    linkState is LinkState.Connecting -> stringResource(R.string.settings_phonelink_state_connecting)
    linkState is LinkState.Error -> linkErrorReason(linkState.reason)
    else -> stringResource(R.string.settings_v3_capability_ready)
}

/** Whether [capability] is usable on a connected link now (the green status step). */
internal fun phoneCapabilityActive(
    linkState: LinkState,
    capabilities: LinkCapabilities,
    capability: String,
): Boolean = linkState is LinkState.Connected && capabilities.isReady(capability)

@Composable
private fun linkErrorReason(reason: LinkErrorReason): String = stringResource(
    when (reason) {
        LinkErrorReason.PAIR_AGAIN -> R.string.settings_phonelink_error_pair_again
        LinkErrorReason.UPDATE_PHONE_APP -> R.string.settings_phonelink_error_update_phone
        LinkErrorReason.KEYSTORE_UNAVAILABLE -> R.string.settings_phonelink_error_keystore
    },
)

/**
 * Status row of the BYDMate Link app a page's phone features run through: [title], [status] and a
 * button to the Phone link page. While [showSetupHelp] is true it first explains what BYDMate
 * Link is, where to get the APK (GitHub releases) and [explanation]; pages pass true while no
 * phone is paired so a set-up page shows its settings without scrolling. [active] is true only
 * while a connected link grants the capability.
 */
@Composable
internal fun PhoneLinkRequirementCard(
    title: String,
    ready: Boolean,
    active: Boolean,
    status: String,
    onOpenPhoneLink: () -> Unit,
    explanation: String? = null,
    showSetupHelp: Boolean = !ready,
) {
    AssistantV3Card {
        if (showSetupHelp) {
            SettingSubhead(stringResource(R.string.settings_v3_phone_link_about_title))
            SettingHint(stringResource(R.string.settings_v3_phone_link_about))
            SettingHint(stringResource(R.string.settings_v3_phone_link_where))
            if (!explanation.isNullOrBlank()) SettingHint(explanation)
        }
        SettingStatusRow(
            title = title,
            description = status,
            ok = active,
            buttonLabel = stringResource(
                if (ready) R.string.settings_v3_phone_link_open else R.string.settings_v3_phone_link_setup,
            ),
            onClick = onOpenPhoneLink,
        )
    }
}
/** Appends [reason] to a phone-dependent row's [base] hint while the capability is not ready. */
internal fun gatedDescription(base: String, enabled: Boolean, reason: String): String =
    if (enabled) base else "$base $reason"

/**
 * Status row of one phone capability from the last reported snapshot (`link_caps` and
 * `link_permissions`, AV-22): green when a connected phone reports the capability ready, orange
 * with the reason otherwise. [capability] is a `ContractNames.CAP_*` name.
 */
@Composable
internal fun PhoneCapabilityStatusRow(
    title: String,
    capability: String,
    capabilities: LinkCapabilities,
    linkState: LinkState,
) {
    SettingStatusRow(
        title = title,
        description = phoneCapabilityReason(linkState, capabilities, capability),
        ok = phoneCapabilityActive(linkState, capabilities, capability),
    )
}
