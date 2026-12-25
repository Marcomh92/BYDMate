@file:Suppress("TooManyFunctions", "MatchingDeclarationName") // one settings subpage: view model, page, status, pairing, unpair and debug cards

package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.bydmate.app.BuildConfig
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.data.automation.pairedBluetoothDevices
import com.bydmate.app.diagnostics.LinkLog
import com.bydmate.app.phonelink.LinkBackendRouter
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkConnectionManager
import com.bydmate.app.phonelink.LinkDebugOptions
import com.bydmate.app.phonelink.LinkErrorReason
import com.bydmate.app.phonelink.LinkPairingFailureReason
import com.bydmate.app.phonelink.LinkPairingManager
import com.bydmate.app.phonelink.LinkPairingState
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.TcpLinkTransport
import com.bydmate.app.phonelink.UnpairOutcome
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.theme.BydTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Named
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * State of the Settings -> Assistant -> Phone link subpage.
 *
 * Exposes the link state, the last link problem in plain words, pairing progress, the phones
 * paired over Bluetooth, the unpair confirmation and the debug-only transport options. Kept
 * separate from `SettingsViewModel` so that one stays unchanged. The calendar cache is only asked
 * for a throttled refresh while connected; the calendar for new events is picked on the
 * Calendar & reminders page (SET-17).
 */
@HiltViewModel
@Suppress("LongParameterList") // Hilt-injected view model: one collaborator per phone link subsystem
class SettingsPhoneLinkViewModel @Inject constructor(
    private val client: LinkClient,
    private val pairingManager: LinkPairingManager,
    private val connectionManager: LinkConnectionManager,
    private val pairingStore: LinkPairingStore,
    private val calendarCache: LinkCalendarCache,
    private val settings: AssistantSettings,
    private val debugOptions: LinkDebugOptions,
    private val router: LinkBackendRouter,
    @Named("phonelink") private val linkScope: CoroutineScope,
) : ViewModel() {

    /** Current link state (Unpaired / Disconnected / Connecting / Connected / Error). */
    val linkState: StateFlow<LinkState> = client.state

    /** The phone's persisted capabilities from the last `session.hello` or `session.status`. */
    val capabilities: StateFlow<LinkCapabilities> = client.capabilities

    /** Pairing progress of [LinkPairingManager]. */
    val pairingState: StateFlow<LinkPairingState> = pairingManager.state

    /** Whether the debug-only TCP transport is on; always false in release builds. */
    val useTcp: StateFlow<Boolean> = debugOptions.useTcp

    /** Whether operations go to the fake phone; always false in release builds. */
    val fakeActive: StateFlow<Boolean> = router.fakeActive

    /** Whether debug-only options are shown (debug builds only). */
    val debugAvailable: Boolean = BuildConfig.DEBUG

    private val _pairedPhoneName = MutableStateFlow(pairingStore.record()?.phoneName)

    /** Name of the paired phone from the pairing record, or null when none is stored. */
    val pairedPhoneName: StateFlow<String?> = _pairedPhoneName.asStateFlow()

    private val _devices = MutableStateFlow<List<PairedBluetoothDevice>>(emptyList())

    /** Bonded phones the driver can pick for pairing. */
    val devices: StateFlow<List<PairedBluetoothDevice>> = _devices.asStateFlow()

    private val _confirmedCode = MutableStateFlow<LinkPairingState.ShowCode?>(null)

    /**
     * The code the driver last confirmed, kept on screen while the phone's own confirmation is
     * outstanding so the person holding the phone can still compare it.
     */
    val confirmedCode: StateFlow<LinkPairingState.ShowCode?> = _confirmedCode.asStateFlow()

    private val _unpairOutcome = MutableStateFlow<UnpairOutcome?>(null)

    /** Result of an unpair action, for the disconnected-car hint; null once a new pairing begins. */
    val unpairOutcome: StateFlow<UnpairOutcome?> = _unpairOutcome.asStateFlow()

    private val _unpairConfirmVisible = MutableStateFlow(false)

    /** True while the unpair confirmation dialog is shown (SET-10: no one-tap unpair). */
    val unpairConfirmVisible: StateFlow<Boolean> = _unpairConfirmVisible.asStateFlow()

    /**
     * Reason code of the newest link problem ([LinkLog.lastProblem]), or null when none was
     * recorded. Content-free (reason codes only); the page resolves it to the app language
     * through string resources (LNK-8).
     */
    val lastProblemReason: StateFlow<String?> = LinkLog.lastProblem
        .map { it?.reason }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = LinkLog.lastProblem.value?.reason,
        )

    /**
     * [lastProblemReason] in English plain words from [LinkLog.plainWords], or null when none
     * was recorded; the page renders [lastProblemReason] through resources instead so its text
     * follows the app language.
     */
    val lastProblem: StateFlow<String?> = lastProblemReason
        .map { reason -> reason?.let { LinkLog.plainWords(it) } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = lastProblemReason.value?.let { LinkLog.plainWords(it) },
        )

    init {
        viewModelScope.launch {
            client.state.collect { state ->
                _pairedPhoneName.value = pairingStore.record()?.phoneName
                forgetOutdatedPairingResults(state)
                // The first exchange fills the cache on connect; only ask for a throttled
                // refresh here when the page opens with an empty cache while connected.
                if (state is LinkState.Connected && calendarCache.events.value.isEmpty()) {
                    calendarCache.requestRefresh()
                }
            }
        }
    }

    /** An unpair hint is over once a phone is paired; a "paired" card is over once none is. */
    private fun forgetOutdatedPairingResults(state: LinkState) {
        if (state !is LinkState.Unpaired) {
            _unpairOutcome.value = null
        } else if (pairingManager.state.value is LinkPairingState.Paired) {
            pairingManager.reset()
        }
    }

    /** Reloads the bonded phone list from Bluetooth. */
    fun loadBondedDevices() {
        _devices.value = pairedBluetoothDevices()
    }

    /** Starts pairing with the chosen bonded phone. */
    fun startPairing(device: PairedBluetoothDevice) {
        _unpairOutcome.value = null
        _confirmedCode.value = null
        pairingManager.start(device)
    }

    /** The driver confirmed that both screens show the same code. */
    fun confirmPairing() {
        _confirmedCode.value = pairingManager.state.value as? LinkPairingState.ShowCode
        pairingManager.confirm()
    }

    /** Cancels the running pairing attempt. */
    fun cancelPairing() {
        pairingManager.cancel()
    }

    /** Dismisses a pairing failure or the paired confirmation and returns to the bonded-phone list. */
    fun dismissPairingFailure() {
        pairingManager.reset()
    }

    /** Asks the connection manager to reconnect now (for example after updating the phone app). */
    fun requestReconnect() {
        connectionManager.requestReconnect()
    }

    /** Asks the driver to confirm unpairing before anything is deleted (SET-10). */
    fun askUnpair() {
        _unpairConfirmVisible.value = true
    }

    /** Closes the unpair confirmation dialog without unpairing. */
    fun dismissUnpair() {
        _unpairConfirmVisible.value = false
    }

    /** The driver confirmed unpairing; runs it in the link's scope (LNK-13). */
    fun confirmUnpair() {
        _unpairConfirmVisible.value = false
        unpair()
    }

    /**
     * Unpairs the phone: sends `session.unpair` when connected, then deletes the key, the record
     * and the write-calendar choice.
     *
     * Runs in the phone link's own scope, not `viewModelScope`: leaving Settings during the up
     * to 7 s phone wait must not cancel the local half of unpairing (LNK-13).
     */
    fun unpair() {
        linkScope.launch {
            val outcome = connectionManager.unpair()
            _unpairOutcome.value = outcome
            settings.setCalendarWriteId(null)
        }
    }

    /** Switches the debug-only TCP transport and reconnects so it takes effect. */
    fun setUseTcp(enabled: Boolean) {
        debugOptions.setUseTcp(enabled)
        connectionManager.requestReconnect()
    }

    /** Switches operations between the real phone and the debug fake phone. */
    fun setFakeActive(enabled: Boolean) {
        router.setFakeActive(enabled)
    }
}

/**
 * Settings -> Assistant -> Phone link (plan section 4.13): link status with the phone's setup
 * state, pairing with the 6-digit code and [Codes match]/[Cancel], unpairing, and debug-only
 * transport options. The write-calendar picker lives only on the Calendar & reminders page
 * (SET-17). The page renders directly in the settings detail pane without its own box,
 * background or scroll so there is no box inside a box (SET-18).
 */
@Composable
fun SettingsPhoneLinkPage(
    onBack: () -> Unit,
    viewModel: SettingsPhoneLinkViewModel = hiltViewModel(),
) {
    val linkState by viewModel.linkState.collectAsStateWithLifecycle()
    val capabilities by viewModel.capabilities.collectAsStateWithLifecycle()
    val pairingState by viewModel.pairingState.collectAsStateWithLifecycle()
    val pairedPhoneName by viewModel.pairedPhoneName.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val unpairOutcome by viewModel.unpairOutcome.collectAsStateWithLifecycle()
    val unpairConfirmVisible by viewModel.unpairConfirmVisible.collectAsStateWithLifecycle()
    val lastProblemReason by viewModel.lastProblemReason.collectAsStateWithLifecycle()
    val useTcp by viewModel.useTcp.collectAsStateWithLifecycle()
    val fakeActive by viewModel.fakeActive.collectAsStateWithLifecycle()
    val confirmedCode by viewModel.confirmedCode.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { viewModel.loadBondedDevices() }

    val isUnpaired = linkState is LinkState.Unpaired

    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AssistantBackRow(onBack = onBack)
        SectionHeader(text = stringResource(R.string.settings_phonelink_title))
        if (isUnpaired) SettingHint(stringResource(R.string.settings_v3_phone_link_about))

        LinkStatusCard(
            linkState = linkState,
            capabilities = capabilities,
            pairedPhoneName = pairedPhoneName,
            unpairOutcome = unpairOutcome,
            lastProblemReason = lastProblemReason,
            onReconnect = viewModel::requestReconnect,
        )

        // Always shown: a paired user can re-pair another bonded phone directly; a new pairing
        // replaces the old one (LP.4). While the debug TCP transport is on (debug builds only),
        // the loopback endpoint is offered as a synthetic target so TCP can be used without a
        // bonded Bluetooth phone (LNK-9).
        val pairingDevices = if (viewModel.debugAvailable && useTcp) {
            devices + PairedBluetoothDevice(
                name = stringResource(R.string.settings_phonelink_debug_tcp),
                address = "${TcpLinkTransport.HOST}:${TcpLinkTransport.PORT}",
            )
        } else {
            devices
        }
        PairingSection(
            pairingState = pairingState,
            confirmedCode = confirmedCode,
            devices = pairingDevices,
            onStart = viewModel::startPairing,
            onConfirm = viewModel::confirmPairing,
            onCancel = viewModel::cancelPairing,
            onReset = viewModel::dismissPairingFailure,
            onRefresh = viewModel::loadBondedDevices,
        )

        if (!isUnpaired) {
            UnpairSection(onUnpair = viewModel::askUnpair)
        }

        if (unpairConfirmVisible) {
            UnpairConfirmDialog(onConfirm = viewModel::confirmUnpair, onDismiss = viewModel::dismissUnpair)
        }

        if (viewModel.debugAvailable) {
            DebugSection(
                useTcp = useTcp,
                fakeActive = fakeActive,
                onUseTcp = viewModel::setUseTcp,
                onFakeActive = viewModel::setFakeActive,
            )
        }
    }
}

@Composable
private fun LinkStatusCard(
    linkState: LinkState,
    capabilities: LinkCapabilities,
    pairedPhoneName: String?,
    unpairOutcome: UnpairOutcome?,
    lastProblemReason: String?,
    onReconnect: () -> Unit,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_phonelink_status_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            val connected = linkState is LinkState.Connected
            val statusTitle = when (linkState) {
                is LinkState.Connected -> stringResource(R.string.settings_phonelink_state_connected)
                is LinkState.Connecting -> stringResource(R.string.settings_phonelink_state_connecting)
                is LinkState.Disconnected -> stringResource(R.string.settings_phonelink_state_disconnected)
                is LinkState.Unpaired -> stringResource(R.string.settings_phonelink_state_unpaired)
                is LinkState.Error -> stringResource(R.string.settings_phonelink_state_error)
            }
            // The button matches the state (LNK-13): pair-again needs a new pairing, not a
            // reconnect that cannot succeed.
            val errorReason = (linkState as? LinkState.Error)?.reason
            val canReconnect = linkState is LinkState.Disconnected ||
                (errorReason != null && errorReason != LinkErrorReason.PAIR_AGAIN)
            SettingStatusRow(
                title = statusTitle,
                description = null,
                ok = connected,
                buttonLabel = if (canReconnect) stringResource(R.string.settings_phonelink_reconnect) else null,
                onClick = if (canReconnect) onReconnect else null,
            )
            when (linkState) {
                is LinkState.Connected -> ConnectedDetails(linkState, pairedPhoneName)
                is LinkState.Disconnected -> PhoneNameRow(pairedPhoneName)
                is LinkState.Error -> ErrorHint(linkState.reason)
                is LinkState.Connecting, is LinkState.Unpaired -> Unit
            }
            // The last link problem in plain words in the app language (LNK-8): content-free,
            // and shown in release builds too so a driver can act on it without the debug log.
            lastProblemReason?.takeUnless { connected }?.let { reason ->
                SettingHint(linkProblemText(reason), color = colors.accentOrange)
            }
            // The phone's setup state from the last session stays visible while disconnected.
            if (linkState !is LinkState.Connected && linkState !is LinkState.Unpaired &&
                capabilities.setup?.autoStart == false
            ) {
                SettingHint(stringResource(R.string.settings_phonelink_setup_auto_start), color = colors.accentOrange)
            }
            if (linkState !is LinkState.Unpaired && capabilities.hasState) {
                CapabilitiesBlock(capabilities)
            }
            unpairOutcome?.let { outcome ->
                if (outcome == UnpairOutcome.UNPAIRED_PHONE_NOTIFIED) {
                    SettingHint(stringResource(R.string.settings_phonelink_unpair_hint_done))
                } else {
                    SettingHint(
                        stringResource(R.string.settings_phonelink_unpair_hint_local),
                        color = colors.accentOrange,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectedDetails(state: LinkState.Connected, pairedPhoneName: String?) {
    val colors = BydTheme.colors
    PhoneNameRow(state.phoneName ?: pairedPhoneName)
    val setup = state.capabilities.setup
    if (setup != null && !setup.autoStart) {
        SettingHint(stringResource(R.string.settings_phonelink_setup_auto_start), color = colors.accentOrange)
    }
    if (setup != null && !setup.notificationAccess) {
        SettingHint(stringResource(R.string.settings_phonelink_setup_notification), color = colors.accentOrange)
    }
}

@Composable
private fun PhoneNameRow(phoneName: String?) {
    if (!phoneName.isNullOrBlank()) {
        SettingInfoRow(title = stringResource(R.string.settings_phonelink_phone_label), description = phoneName)
    }
}

@Composable
private fun ErrorHint(reason: LinkErrorReason) {
    val colors = BydTheme.colors
    val message = when (reason) {
        LinkErrorReason.PAIR_AGAIN -> stringResource(R.string.settings_phonelink_error_pair_again)
        LinkErrorReason.UPDATE_PHONE_APP -> stringResource(R.string.settings_phonelink_error_update_phone)
        LinkErrorReason.KEYSTORE_UNAVAILABLE -> stringResource(R.string.settings_phonelink_error_keystore)
    }
    SettingHint(message, color = colors.accentOrange)
}

@Composable
private fun CapabilitiesBlock(capabilities: LinkCapabilities) {
    val colors = BydTheme.colors
    SettingSubhead(stringResource(R.string.settings_phonelink_capability_header))
    CAPABILITY_ROWS.forEach { row ->
        val state = capabilities.stateOf(row.capability)
        val description = when (state) {
            LinkCapabilityStatus.READY -> stringResource(R.string.settings_phonelink_cap_ready)
            LinkCapabilityStatus.NEEDS_PERMISSION -> stringResource(
                R.string.settings_phonelink_cap_needs_permission,
                missingPermissionsLabel(capabilities.missingPermissions(row.capability)),
            )
            LinkCapabilityStatus.DISABLED -> stringResource(R.string.settings_phonelink_cap_disabled)
            LinkCapabilityStatus.UNSUPPORTED, LinkCapabilityStatus.OTHER -> stringResource(R.string.settings_phonelink_cap_unsupported)
        }
        Text(
            text = "${stringResource(row.labelRes)} · $description",
            color = if (state == LinkCapabilityStatus.READY) colors.textSecondary else colors.textMuted,
            fontSize = 13.sp,
            modifier = Modifier.padding(vertical = 3.dp),
        )
    }
}

private data class CapabilityRow(val capability: String, val labelRes: Int)

private val CAPABILITY_ROWS = listOf(
    CapabilityRow(ContractNames.CAP_MESSAGES, R.string.settings_phonelink_cap_messages),
    CapabilityRow(ContractNames.CAP_CALENDAR, R.string.settings_phonelink_cap_calendar),
    CapabilityRow(ContractNames.CAP_CONTACTS, R.string.settings_phonelink_cap_contacts),
    CapabilityRow(ContractNames.CAP_SMS, R.string.settings_phonelink_cap_sms),
    CapabilityRow(ContractNames.CAP_CALLS, R.string.settings_phonelink_cap_calls),
    CapabilityRow(ContractNames.CAP_CALL_LOG, R.string.settings_phonelink_cap_call_log),
    CapabilityRow(ContractNames.CAP_CALL_CONTROL, R.string.settings_phonelink_cap_call_control),
)

@Composable
private fun missingPermissionsLabel(missing: List<String>): String {
    if (missing.isEmpty()) return ""
    val labels = ArrayList<String>(missing.size)
    for (permission in missing) labels.add(permissionLabel(permission))
    return labels.joinToString(", ")
}

@Composable
private fun permissionLabel(permission: String): String = when (permission) {
    ContractNames.PERM_NOTIFICATION_ACCESS -> stringResource(R.string.settings_phonelink_perm_notification_access)
    ContractNames.PERM_CALENDAR -> stringResource(R.string.settings_phonelink_perm_calendar)
    ContractNames.PERM_CONTACTS -> stringResource(R.string.settings_phonelink_perm_contacts)
    ContractNames.PERM_SMS -> stringResource(R.string.settings_phonelink_perm_sms)
    ContractNames.PERM_CALL_LOG -> stringResource(R.string.settings_phonelink_perm_call_log)
    ContractNames.PERM_PHONE_STATE -> stringResource(R.string.settings_phonelink_perm_phone_state)
    ContractNames.PERM_ANSWER_CALLS -> stringResource(R.string.settings_phonelink_perm_answer_calls)
    else -> permission
}

@Composable
private fun PairingSection(
    pairingState: LinkPairingState,
    confirmedCode: LinkPairingState.ShowCode?,
    devices: List<PairedBluetoothDevice>,
    onStart: (PairedBluetoothDevice) -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onReset: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_phonelink_pair_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            when (pairingState) {
                is LinkPairingState.ShowCode -> PairingCodeBlock(pairingState, onConfirm, onCancel)
                LinkPairingState.WaitingForPhone -> PairingWaitingBlock(confirmedCode, onCancel)
                is LinkPairingState.Paired -> PairingPairedBlock(pairingState.phoneName, onReset)
                is LinkPairingState.Connecting -> PairingConnectingBlock(pairingState, onCancel)
                is LinkPairingState.Failed -> PairingFailedBlock(pairingState.reason, onReset)
                LinkPairingState.Idle -> PairingDeviceList(devices, onStart, onRefresh)
            }
        }
    }
}

@Composable
private fun PairingCodeBlock(state: LinkPairingState.ShowCode, onConfirm: () -> Unit, onCancel: () -> Unit) {
    val colors = BydTheme.colors
    Text(
        text = stringResource(R.string.settings_phonelink_pair_code_title),
        color = colors.textPrimary,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
    )
    val peer = state.peerName.ifBlank { state.deviceName }
    if (peer.isNotBlank()) {
        Text(text = peer, color = colors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
    }
    PairingCode(state.code)
    SettingHint(stringResource(R.string.settings_phonelink_pair_code_hint))
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = onConfirm,
            colors = ButtonDefaults.buttonColors(containerColor = colors.accentGreen, contentColor = colors.onAccent),
        ) { Text(stringResource(R.string.settings_phonelink_pair_confirm)) }
        OutlinedButton(onClick = onCancel) {
            Text(stringResource(R.string.settings_phonelink_pair_cancel), color = colors.textPrimary)
        }
    }
}

@Composable
private fun PairingCode(code: String) {
    Text(
        text = code,
        color = BydTheme.colors.accentGreen,
        fontSize = 48.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 4.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
    )
}

@Composable
private fun PairingConnectingBlock(state: LinkPairingState.Connecting, onCancel: () -> Unit) {
    SettingActionRow(
        title = stringResource(R.string.settings_phonelink_pair_connecting, state.device.name.ifBlank { state.device.address }),
        buttonLabel = stringResource(R.string.settings_phonelink_pair_cancel),
        onClick = onCancel,
        style = SettingButtonStyle.Warning,
    )
}

@Composable
private fun PairingWaitingBlock(confirmedCode: LinkPairingState.ShowCode?, onCancel: () -> Unit) {
    confirmedCode?.let { PairingCode(it.code) }
    SettingActionRow(
        title = stringResource(R.string.settings_phonelink_pair_waiting),
        buttonLabel = stringResource(R.string.settings_phonelink_pair_cancel),
        onClick = onCancel,
        style = SettingButtonStyle.Warning,
    )
}

@Composable
private fun PairingPairedBlock(phoneName: String, onDone: () -> Unit) {
    SettingActionRow(
        title = stringResource(R.string.settings_phonelink_paired, phoneName),
        buttonLabel = stringResource(R.string.settings_phonelink_pair_done),
        onClick = onDone,
        style = SettingButtonStyle.Primary,
    )
}

@Composable
private fun PairingFailedBlock(reason: LinkPairingFailureReason, onReset: () -> Unit) {
    val message = when (reason) {
        LinkPairingFailureReason.NOT_IN_PAIRING_MODE -> stringResource(R.string.settings_phonelink_pair_fail_not_in_mode)
        LinkPairingFailureReason.CANCELLED -> stringResource(R.string.settings_phonelink_pair_fail_cancelled)
        LinkPairingFailureReason.FAILED -> stringResource(R.string.settings_phonelink_pair_fail_failed)
        LinkPairingFailureReason.VERSION -> stringResource(R.string.settings_phonelink_pair_fail_version)
        LinkPairingFailureReason.KEY_STORE_UNAVAILABLE -> stringResource(R.string.settings_phonelink_error_keystore)
    }
    SettingActionRow(
        title = message,
        buttonLabel = stringResource(R.string.settings_phonelink_pair_again),
        onClick = onReset,
        style = SettingButtonStyle.Primary,
    )
}

@Composable
private fun PairingDeviceList(
    devices: List<PairedBluetoothDevice>,
    onStart: (PairedBluetoothDevice) -> Unit,
    onRefresh: () -> Unit,
) {
    SettingHint(stringResource(R.string.settings_phonelink_pair_hint))
    if (devices.isEmpty()) {
        SettingActionRow(
            title = stringResource(R.string.settings_phonelink_pair_no_devices),
            buttonLabel = stringResource(R.string.settings_phonelink_pair_refresh),
            onClick = onRefresh,
        )
        return
    }
    devices.forEach { device ->
        SettingActionRow(
            title = device.name.ifBlank { device.address },
            description = device.address,
            buttonLabel = stringResource(R.string.settings_phonelink_pair_button),
            onClick = { onStart(device) },
            style = SettingButtonStyle.Primary,
        )
    }
    SettingActionRow(
        title = stringResource(R.string.settings_phonelink_pair_list_title),
        buttonLabel = stringResource(R.string.settings_phonelink_pair_refresh),
        onClick = onRefresh,
    )
}

@Composable
private fun UnpairSection(onUnpair: () -> Unit) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_phonelink_unpair_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            SettingActionRow(
                title = stringResource(R.string.settings_phonelink_unpair_title),
                description = stringResource(R.string.settings_phonelink_unpair_description),
                buttonLabel = stringResource(R.string.settings_phonelink_unpair_button),
                onClick = onUnpair,
                style = SettingButtonStyle.Warning,
            )
        }
    }
}

@Composable
private fun UnpairConfirmDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.settings_phonelink_unpair_confirm_title),
                color = colors.textPrimary,
            )
        },
        text = {
            Text(
                stringResource(R.string.settings_phonelink_unpair_confirm_text),
                color = colors.textSecondary,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_phonelink_unpair_button), color = colors.accentOrange)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_phonelink_pair_cancel), color = colors.textSecondary)
            }
        },
    )
}

@Composable
private fun DebugSection(
    useTcp: Boolean,
    fakeActive: Boolean,
    onUseTcp: (Boolean) -> Unit,
    onFakeActive: (Boolean) -> Unit,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_phonelink_debug_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_phonelink_debug_tcp),
                description = stringResource(R.string.settings_phonelink_debug_tcp_description),
                checked = useTcp,
                onCheckedChange = onUseTcp,
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_phonelink_debug_fake),
                description = stringResource(R.string.settings_phonelink_debug_fake_description),
                checked = fakeActive,
                onCheckedChange = onFakeActive,
            )
        }
    }
}
