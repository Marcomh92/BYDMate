@file:Suppress("TooManyFunctions", "MatchingDeclarationName") // one settings subpage: view model, page, status, pairing, calendar, unpair and debug cards

package com.bydmate.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.UnpairOutcome
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.ui.theme.BydTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * State of the Settings -> Assistant -> Phone link subpage.
 *
 * Exposes the link state, pairing progress, bonded phones, the writable calendars for the
 * write-calendar choice and the debug-only transport options. Kept separate from
 * `SettingsViewModel` so that one stays unchanged; P14-U1 attaches [SettingsPhoneLinkPage] to
 * the settings navigation and search index.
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
) : ViewModel() {

    /** Current link state (Unpaired / Disconnected / Connecting / Connected / Error). */
    val linkState: StateFlow<LinkState> = client.state

    /** The phone's persisted capabilities from the last `session.hello` or `session.status`. */
    val capabilities: StateFlow<LinkCapabilities> = client.capabilities

    /** Pairing progress of [LinkPairingManager]. */
    val pairingState: StateFlow<LinkPairingState> = pairingManager.state

    /** The phone's calendars from the in-memory cache (for the write-calendar choice). */
    val calendars: StateFlow<List<PhoneCalendar>> = calendarCache.calendars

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

    private val _writeCalendarId = MutableStateFlow(settings.calendarWriteId())

    /** The calendar chosen for new events (`calendar_write_id`), or null while unset. */
    val writeCalendarId: StateFlow<String?> = _writeCalendarId.asStateFlow()

    private val _unpairOutcome = MutableStateFlow<UnpairOutcome?>(null)

    /** Result of the last unpair action, for the disconnected-car hint. */
    val unpairOutcome: StateFlow<UnpairOutcome?> = _unpairOutcome.asStateFlow()

    init {
        viewModelScope.launch {
            client.state.collect { state ->
                _pairedPhoneName.value = pairingStore.record()?.phoneName
                // The first exchange fills the cache on connect; only ask for a throttled
                // refresh here when the page opens with an empty cache while connected.
                if (state is LinkState.Connected && calendarCache.events.value.isEmpty()) {
                    calendarCache.requestRefresh()
                }
            }
        }
    }

    /** Reloads the bonded phone list from Bluetooth. */
    fun loadBondedDevices() {
        _devices.value = pairedBluetoothDevices()
    }

    /** Starts pairing with the chosen bonded phone. */
    fun startPairing(device: PairedBluetoothDevice) {
        pairingManager.start(device)
    }

    /** The driver confirmed that both screens show the same code. */
    fun confirmPairing() {
        pairingManager.confirm()
    }

    /** Cancels the running pairing attempt. */
    fun cancelPairing() {
        pairingManager.cancel()
    }

    /** Dismisses a pairing failure and returns to the bonded-phone list. */
    fun dismissPairingFailure() {
        pairingManager.reset()
    }

    /** Asks the connection manager to reconnect now (for example after updating the phone app). */
    fun requestReconnect() {
        connectionManager.requestReconnect()
    }

    /**
     * Unpairs the phone: sends `session.unpair` when connected, then deletes the key, the record
     * and the write-calendar choice.
     */
    fun unpair() {
        viewModelScope.launch {
            _unpairOutcome.value = connectionManager.unpair()
            settings.setCalendarWriteId(null)
            _writeCalendarId.value = null
        }
    }

    /** Stores the chosen calendar for new events (`calendar_write_id`). */
    fun selectWriteCalendar(calendarId: String) {
        settings.setCalendarWriteId(calendarId)
        _writeCalendarId.value = calendarId
    }

    /** Requests a throttled calendar cache refresh while a session is connected. */
    fun refreshCalendars() {
        calendarCache.requestRefresh()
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
 * state, pairing with the 6-digit code and [Codes match]/[Cancel], the write-calendar choice,
 * unpairing, and debug-only transport options.
 *
 * P14-U1 attaches this page to the settings navigation and the search index.
 */
@Composable
fun SettingsPhoneLinkPage(
    onBack: () -> Unit,
    viewModel: SettingsPhoneLinkViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val linkState by viewModel.linkState.collectAsStateWithLifecycle()
    val capabilities by viewModel.capabilities.collectAsStateWithLifecycle()
    val pairingState by viewModel.pairingState.collectAsStateWithLifecycle()
    val calendars by viewModel.calendars.collectAsStateWithLifecycle()
    val pairedPhoneName by viewModel.pairedPhoneName.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val writeCalendarId by viewModel.writeCalendarId.collectAsStateWithLifecycle()
    val unpairOutcome by viewModel.unpairOutcome.collectAsStateWithLifecycle()
    val useTcp by viewModel.useTcp.collectAsStateWithLifecycle()
    val fakeActive by viewModel.fakeActive.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { viewModel.loadBondedDevices() }

    val isUnpaired = linkState is LinkState.Unpaired
    val isConnected = linkState is LinkState.Connected

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.navyDark)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AssistantBackRow(onBack = onBack)
        SectionHeader(text = stringResource(R.string.settings_phonelink_title))

        LinkStatusCard(
            linkState = linkState,
            capabilities = capabilities,
            pairedPhoneName = pairedPhoneName,
            unpairOutcome = unpairOutcome,
            onReconnect = viewModel::requestReconnect,
        )

        // Always shown: a paired user can re-pair another bonded phone directly; a new pairing
        // replaces the old one (LP.4).
        PairingSection(
            pairingState = pairingState,
            devices = devices,
            onStart = viewModel::startPairing,
            onConfirm = viewModel::confirmPairing,
            onCancel = viewModel::cancelPairing,
            onReset = viewModel::dismissPairingFailure,
            onRefresh = viewModel::loadBondedDevices,
        )

        if (isConnected || calendars.isNotEmpty()) {
            WriteCalendarSection(
                calendars = calendars,
                writeCalendarId = writeCalendarId,
                onSelect = viewModel::selectWriteCalendar,
            )
        }

        if (!isUnpaired || unpairOutcome != null) {
            UnpairSection(onUnpair = viewModel::unpair)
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
            val canReconnect = linkState is LinkState.Disconnected || linkState is LinkState.Error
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
    Text(
        text = state.code,
        color = colors.accentGreen,
        fontSize = 48.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 4.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
    )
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
private fun PairingConnectingBlock(state: LinkPairingState.Connecting, onCancel: () -> Unit) {
    SettingHint(stringResource(R.string.settings_phonelink_pair_connecting, state.device.name.ifBlank { state.device.address }))
    SettingActionRow(
        title = stringResource(R.string.settings_phonelink_pair_code_title),
        buttonLabel = stringResource(R.string.settings_phonelink_pair_cancel),
        onClick = onCancel,
        style = SettingButtonStyle.Warning,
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
private fun WriteCalendarSection(
    calendars: List<PhoneCalendar>,
    writeCalendarId: String?,
    onSelect: (String) -> Unit,
) {
    val colors = BydTheme.colors
    val writable = calendars.filter { it.writable }
    SectionHeader(text = stringResource(R.string.settings_phonelink_calendar_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            SettingHint(stringResource(R.string.settings_phonelink_calendar_hint))
            if (writable.isEmpty()) {
                SettingHint(stringResource(R.string.settings_phonelink_calendar_unavailable))
            } else {
                writable.forEach { calendar ->
                    SettingValueRow(
                        title = calendar.name,
                        description = calendar.accountName,
                        value = if (calendar.calendarId == writeCalendarId) {
                            stringResource(R.string.settings_phonelink_calendar_selected)
                        } else {
                            ""
                        },
                        onClick = { onSelect(calendar.calendarId) },
                    )
                }
            }
        }
    }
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
