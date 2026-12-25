package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.diagnostics.LinkLog
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.ui.settings.SettingsPhoneLinkViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [SettingsPhoneLinkViewModel] pairing-flow state (W-02/TST-6): the initial paired phone name
 * comes from the pairing store, pairing state mirrors the manager's flow and the four pairing
 * actions delegate, unpair clears the write calendar and publishes its outcome, and outdated
 * pairing results are dropped (link:L2, L3, ui:M5, M6). Collaborators are mocks wired to real StateFlows where the
 * view model collects them; `loadBondedDevices` is not exercised (it reads the live Bluetooth
 * adapter, a device concern outside this unit).
 *
 * Note: this file lives under `phonelink/` (the W-02 ownership boundary) rather than mirroring
 * `ui/settings/`; move it with the production file if PAT-007 mirroring is reasserted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsPhoneLinkViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val linkState = MutableStateFlow<LinkState>(LinkState.Disconnected)
    private val pairingState = MutableStateFlow<LinkPairingState>(LinkPairingState.Idle)

    private val client = mockk<LinkClient>(relaxed = true)
    private val pairingManager = mockk<LinkPairingManager>(relaxed = true)
    private val connectionManager = mockk<LinkConnectionManager>(relaxed = true)
    private val pairingStore = mockk<LinkPairingStore>(relaxed = true)
    private val calendarCache = mockk<LinkCalendarCache>(relaxed = true)
    private val settings = mockk<AssistantSettings>(relaxed = true)
    private val debugOptions = mockk<LinkDebugOptions>(relaxed = true)
    private val router = mockk<LinkBackendRouter>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { client.state } returns linkState
        every { client.capabilities } returns MutableStateFlow(LinkCapabilities.empty())
        every { pairingManager.state } returns pairingState
        every { calendarCache.calendars } returns MutableStateFlow<List<PhoneCalendar>>(emptyList())
        every { calendarCache.events } returns MutableStateFlow<List<PhoneEvent>>(emptyList())
        every { debugOptions.useTcp } returns MutableStateFlow(false)
        every { router.fakeActive } returns MutableStateFlow(false)
        every { settings.calendarWriteId() } returns "cal-1"
        every { pairingStore.record() } returns LinkPairingRecord(
            phoneId = Lp14Vectors.phoneId,
            phoneName = "Invented Phone",
            deviceAddress = "AA:BB:CC:DD:EE:FF",
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = SettingsPhoneLinkViewModel(
        client = client,
        pairingManager = pairingManager,
        connectionManager = connectionManager,
        pairingStore = pairingStore,
        calendarCache = calendarCache,
        settings = settings,
        debugOptions = debugOptions,
        router = router,
        // The link scope unpair runs in: the test dispatcher, so advanceUntilIdle drives it.
        linkScope = CoroutineScope(dispatcher),
    )

    @Test
    fun `initial state shows the paired phone name`() = runTest(dispatcher) {
        val viewModel = viewModel()
        assertEquals("Invented Phone", viewModel.pairedPhoneName.value)
        assertEquals(LinkState.Disconnected, viewModel.linkState.value)
        assertEquals(LinkPairingState.Idle, viewModel.pairingState.value)
    }

    @Test
    fun `pairing state mirrors the manager and actions delegate`() = runTest(dispatcher) {
        val viewModel = viewModel()
        val device = PairedBluetoothDevice(name = "Invented Phone", address = "AA:BB:CC:DD:EE:FF")

        viewModel.startPairing(device)
        verify(exactly = 1) { pairingManager.start(device) }

        val shown = LinkPairingState.ShowCode(
            deviceName = device.name,
            peerName = "Invented Phone",
            code = "123 456",
        )
        pairingState.value = shown
        assertEquals(shown, viewModel.pairingState.value)

        viewModel.confirmPairing()
        verify(exactly = 1) { pairingManager.confirm() }

        viewModel.cancelPairing()
        verify(exactly = 1) { pairingManager.cancel() }

        pairingState.value = LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED)
        viewModel.dismissPairingFailure()
        verify(exactly = 1) { pairingManager.reset() }
        assertEquals(
            LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED),
            viewModel.pairingState.value,
        )
    }

    @Test
    fun `connected with an empty cache requests a calendar refresh`() = runTest(dispatcher) {
        viewModel()
        advanceUntilIdle()
        linkState.value = LinkState.Connected(phoneName = "Invented Phone", capabilities = LinkCapabilities.empty())
        advanceUntilIdle()
        verify(atLeast = 1) { calendarCache.requestRefresh() }
    }

    /** Unpairs as the production manager does: the link reads Unpaired when the call returns. */
    private fun stubUnpair() {
        coEvery { connectionManager.unpair() } answers {
            linkState.value = LinkState.Unpaired
            UnpairOutcome.LOCAL_ONLY
        }
    }

    @Test
    fun `unpair publishes the outcome and clears the write calendar`() = runTest(dispatcher) {
        linkState.value = LinkState.Connected(phoneName = "Invented Phone", capabilities = LinkCapabilities.empty())
        stubUnpair()
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.unpair()
        advanceUntilIdle()

        assertEquals(UnpairOutcome.LOCAL_ONLY, viewModel.unpairOutcome.value)
        verify(exactly = 1) { settings.setCalendarWriteId(null) }
    }

    @Test
    fun `L2 the unpair hint is gone once a phone is paired again`() = runTest(dispatcher) {
        stubUnpair()
        val viewModel = viewModel()
        viewModel.unpair()
        advanceUntilIdle()
        assertEquals(UnpairOutcome.LOCAL_ONLY, viewModel.unpairOutcome.value)

        linkState.value = LinkState.Disconnected
        advanceUntilIdle()

        assertNull(viewModel.unpairOutcome.value)
    }

    @Test
    fun `L2 starting a new pairing drops the unpair hint and the confirmed code`() = runTest(dispatcher) {
        stubUnpair()
        val viewModel = viewModel()
        viewModel.unpair()
        advanceUntilIdle()
        pairingState.value = LinkPairingState.ShowCode("Invented Phone", "Invented Phone", "123 456")
        viewModel.confirmPairing()

        viewModel.startPairing(PairedBluetoothDevice(name = "Other Phone", address = "11:22:33:44:55:66"))

        assertNull(viewModel.unpairOutcome.value)
        assertNull(viewModel.confirmedCode.value)
    }

    @Test
    fun `M5 the confirmed code stays available while the phone has not confirmed yet`() = runTest(dispatcher) {
        val viewModel = viewModel()
        val shown = LinkPairingState.ShowCode("Invented Phone", "Invented Phone", "123 456")
        pairingState.value = shown

        viewModel.confirmPairing()
        pairingState.value = LinkPairingState.WaitingForPhone

        assertEquals(shown, viewModel.confirmedCode.value)
    }

    @Test
    fun `L3 the paired card is dismissed once no phone is paired, not while one is`() = runTest(dispatcher) {
        pairingState.value = LinkPairingState.Paired("Invented Phone")
        viewModel()
        advanceUntilIdle()
        verify(exactly = 0) { pairingManager.reset() }

        linkState.value = LinkState.Unpaired
        advanceUntilIdle()

        verify(exactly = 1) { pairingManager.reset() }
    }

    @Test
    fun `SET-10 confirm unpair runs in the link scope not the view model scope`() = runTest(dispatcher) {
        // The link scope has its OWN scheduler: draining the Main (view-model) scheduler must
        // not run the unpair, draining the link scheduler must. If unpair() ever moved back to
        // viewModelScope this test fails at the first verify.
        val linkScheduler = TestCoroutineScheduler()
        val linkScope = CoroutineScope(StandardTestDispatcher(linkScheduler) + SupervisorJob())
        coEvery { connectionManager.unpair() } returns UnpairOutcome.LOCAL_ONLY
        val viewModel = SettingsPhoneLinkViewModel(
            client = client,
            pairingManager = pairingManager,
            connectionManager = connectionManager,
            pairingStore = pairingStore,
            calendarCache = calendarCache,
            settings = settings,
            debugOptions = debugOptions,
            router = router,
            linkScope = linkScope,
        )

        viewModel.askUnpair()
        assertTrue(viewModel.unpairConfirmVisible.value)
        viewModel.confirmUnpair()
        assertTrue(!viewModel.unpairConfirmVisible.value)

        advanceUntilIdle()
        coVerify(exactly = 0) { connectionManager.unpair() }

        linkScheduler.advanceUntilIdle()
        coVerify(exactly = 1) { connectionManager.unpair() }
        assertEquals(UnpairOutcome.LOCAL_ONLY, viewModel.unpairOutcome.value)
        verify(exactly = 1) { settings.setCalendarWriteId(null) }
    }

    @Test
    fun `LNK-8 last problem state mirrors the link log in plain words`() = runTest(dispatcher) {
        LinkLog.clear()
        try {
            val viewModel = viewModel()
            advanceUntilIdle()
            assertNull("no link problem recorded yet", viewModel.lastProblem.value)

            LinkLog.record(
                LinkLog.Entry(atMs = 1L, op = "connect", direction = "local", reason = "connect_failed"),
            )
            advanceUntilIdle()
            assertNotNull(viewModel.lastProblem.value)
            assertEquals(LinkLog.plainWords("connect_failed"), viewModel.lastProblem.value)

            LinkLog.record(
                LinkLog.Entry(atMs = 2L, op = "handshake", direction = "local", reason = "bad_proof"),
            )
            advanceUntilIdle()
            assertEquals(LinkLog.plainWords("bad_proof"), viewModel.lastProblem.value)

            LinkLog.clear()
            advanceUntilIdle()
            assertNull(viewModel.lastProblem.value)
        } finally {
            LinkLog.clear()
        }
    }

    @Test
    fun `reconnect delegates to the connection manager`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.requestReconnect()
        verify(exactly = 1) { connectionManager.requestReconnect() }
    }
}
