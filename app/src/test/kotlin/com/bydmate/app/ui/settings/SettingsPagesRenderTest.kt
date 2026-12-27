package com.bydmate.app.ui.settings

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.MessageTextDisplay
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.ports.ActiveMute
import com.bydmate.app.assistant.ports.MessageMutesPort
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteKind
import com.bydmate.app.diagnostics.LinkLog
import com.bydmate.app.phonelink.LinkBackendRouter
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkConnectionManager
import com.bydmate.app.phonelink.LinkDebugOptions
import com.bydmate.app.phonelink.LinkPairingManager
import com.bydmate.app.phonelink.LinkPairingRecord
import com.bydmate.app.phonelink.LinkPairingState
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.ui.theme.BYDMateTheme
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The phone-related settings pages as the driver sees them: each real composable is rendered and
 * read through its semantics tree, so a control that is greyed out, hidden off-screen or missing
 * fails here (ui:H1, M1, M4-M9, link:L2, proactive-startup:M1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w1280dp-h4000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsPagesRenderTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var controller: ActivityController<ComponentActivity>? = null

    // Compose's own frame clock is created once per process, on a looper Robolectric resets per test.
    private val frameClock = BroadcastFrameClock()
    private var recomposer: Recomposer? = null

    private val linkState = MutableStateFlow<LinkState>(LinkState.Disconnected)
    private val pairingState = MutableStateFlow<LinkPairingState>(LinkPairingState.Idle)

    private val readyCapabilities = LinkCapabilities(
        updatedAtMs = 1L,
        capabilities = listOf(ContractNames.CAP_CALENDAR, ContractNames.CAP_MESSAGES)
            .associateWith { LinkCapability(1, LinkCapabilityStatus.READY) },
    )

    @Before
    fun setUp() {
        LinkLog.clear()
    }

    @After
    fun tearDown() {
        closeScreen()
        LinkLog.clear()
    }

    // --- rendering and semantics ---

    private fun render(widthDp: Int = 1000, content: @Composable () -> Unit) {
        val started = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = started
        val context = Handler(Looper.getMainLooper()).asCoroutineDispatcher() + frameClock
        val composer = Recomposer(context)
        recomposer = composer
        CoroutineScope(context).launch { composer.runRecomposeAndApplyChanges() }
        started.get().setContent(parent = composer) {
            BYDMateTheme {
                Column(Modifier.width(widthDp.dp).verticalScroll(rememberScrollState())) { content() }
            }
        }
        settle()
    }

    private fun settle() {
        repeat(5) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            frameClock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun closeScreen() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        recomposer?.cancel()
        recomposer = null
    }

    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view !is ViewGroup) return null
        return (0 until view.childCount).firstNotNullOfOrNull { findRoot(view.getChildAt(it)) }
    }

    private fun nodes(): List<SemanticsNode> {
        val root = findRoot(controller!!.get().window.decorView)
        assertNotNull("nothing was composed", root)
        val found = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            found += node
            node.children.forEach(::walk)
        }
        walk(root!!.semanticsOwner.unmergedRootSemanticsNode)
        return found
    }

    private fun SemanticsNode.text(): String? =
        config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun texts(): List<String> = nodes().mapNotNull { it.text() }

    /** The clickable control that carries [label]. */
    private fun control(label: String): SemanticsNode {
        var node: SemanticsNode? = nodes().firstOrNull { it.text() == label }
        assertNotNull("'$label' is not on screen: ${texts()}", node)
        while (node != null && node.config.getOrNull(SemanticsActions.OnClick) == null) node = node.parent
        assertNotNull("'$label' is not clickable", node)
        return node!!
    }

    private fun SemanticsNode.isEnabled(): Boolean = SemanticsProperties.Disabled !in config

    private fun click(label: String) {
        control(label).config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun string(id: Int, vararg args: Any): String = context.getString(id, *args)

    // --- Proactive page ---

    private fun renderProactive(state: SettingsUiState, viewModel: SettingsViewModel) {
        val client = mockk<LinkClient>(relaxed = true)
        val cache = mockk<LinkCalendarCache>(relaxed = true)
        every { client.state } returns linkState
        every { client.capabilities } returns MutableStateFlow(
            if (linkState.value is LinkState.Unpaired) LinkCapabilities.empty() else readyCapabilities,
        )
        every { cache.calendars } returns MutableStateFlow<List<PhoneCalendar>>(emptyList())
        val linkModel = AssistantV3LinkViewModel(client, cache)
        render { AssistantProactivePage(state = state, viewModel = viewModel, onBack = {}, linkModel = linkModel) }
    }

    /** Disabled "N min" chips: the leave-lead and late-minutes rows when calendar access is missing. */
    private fun disabledMinuteChips(): Int {
        val labels = (AssistantSettings.PROACTIVE_LEAVE_LEAD_MINUTES + AssistantSettings.PROACTIVE_LATE_MINUTES)
            .map { string(R.string.settings_v3_minutes_value, it) }
            .toSet()
        return nodes().count { it.text() in labels && !control(it).isEnabled() }
    }

    private fun control(textNode: SemanticsNode): SemanticsNode {
        var node: SemanticsNode = textNode
        while (node.config.getOrNull(SemanticsActions.OnClick) == null) node = node.parent ?: return textNode
        return node
    }

    @Test
    fun `H1 without a phone the briefing can still be chosen and switched off`() {
        linkState.value = LinkState.Unpaired
        val viewModel = mockk<SettingsViewModel>(relaxed = true)
        renderProactive(SettingsUiState(proactiveBriefing = ProactiveBriefing.FIRST_DRIVE), viewModel)

        for (label in listOf(
            string(R.string.settings_v3_proactive_briefing_off),
            string(R.string.settings_v3_proactive_briefing_when_start),
            string(R.string.settings_v3_proactive_briefing_when_moving),
            string(R.string.settings_v3_proactive_item_weather),
        )) {
            assertTrue("$label needs no phone", control(label).isEnabled())
        }
        assertFalse(
            "the agenda item needs the calendar",
            control(string(R.string.settings_v3_proactive_item_agenda)).isEnabled(),
        )

        click(string(R.string.settings_v3_proactive_briefing_off))
        verify(exactly = 1) { viewModel.setProactiveBriefing(ProactiveBriefing.OFF) }
    }

    @Test
    fun `H1 a leave or late alert that is on can be switched off without a phone, not switched on`() {
        linkState.value = LinkState.Unpaired
        val viewModel = mockk<SettingsViewModel>(relaxed = true)
        renderProactive(SettingsUiState(proactiveLeave = true, proactiveLate = false), viewModel)

        assertTrue(control(string(R.string.settings_v3_proactive_leave_title)).isEnabled())
        assertFalse(control(string(R.string.settings_v3_proactive_late_title)).isEnabled())

        click(string(R.string.settings_v3_proactive_leave_title))
        verify(exactly = 1) { viewModel.setProactiveLeave(false) }
    }

    @Test
    fun `SET-09 car-only rows stay usable without a phone while the calendar choices do not`() {
        linkState.value = LinkState.Unpaired
        renderProactive(SettingsUiState(), mockk(relaxed = true))

        for (title in listOf(
            R.string.settings_v3_proactive_chime_title,
            R.string.settings_v3_proactive_break_title,
            R.string.settings_v3_proactive_closing_title,
            R.string.settings_v3_proactive_weather_title,
            R.string.settings_v3_proactive_arrival_title,
        )) {
            assertTrue(string(title), control(string(title)).isEnabled())
        }
        assertEquals(
            AssistantSettings.PROACTIVE_LEAVE_LEAD_MINUTES.size + AssistantSettings.PROACTIVE_LATE_MINUTES.size,
            disabledMinuteChips(),
        )
    }

    @Test
    fun `SET-09 with calendar access the leave and late choices are usable`() {
        linkState.value = LinkState.Connected(phoneName = "Invented Phone", capabilities = readyCapabilities)
        renderProactive(SettingsUiState(), mockk(relaxed = true))

        assertTrue(control(string(R.string.settings_v3_proactive_leave_title)).isEnabled())
        assertTrue(control(string(R.string.settings_v3_proactive_item_agenda)).isEnabled())
        assertEquals(0, disabledMinuteChips())
    }

    @Test
    fun `M8 each missing capability is stated once on its own line`() {
        linkState.value = LinkState.Unpaired
        renderProactive(SettingsUiState(), mockk(relaxed = true))
        val unpaired = string(R.string.settings_v3_capability_unpaired)

        val status = string(R.string.settings_v3_proactive_reason_calendar, unpaired) + "\n" +
            string(R.string.settings_v3_proactive_reason_messages, unpaired)

        assertTrue(texts().toString(), status in texts())
        assertTrue(texts().none { it.contains("$unpaired $unpaired") })
    }

    // --- Messages page ---

    private fun mutedModel(muted: Int): MutedChatsViewModel {
        val port = mockk<MessageMutesPort>(relaxed = true)
        every { port.active } returns MutableStateFlow(
            (1..muted).map { ActiveMute("m$it", MuteKind.CONTACT, "Contact $it", MuteDuration.ALWAYS, null) },
        )
        return MutedChatsViewModel(port, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
    }

    private fun renderMessages(
        state: SettingsUiState,
        viewModel: SettingsViewModel,
        muted: Int = 0,
        onOpenMutedChats: () -> Unit = {},
    ) {
        val client = mockk<LinkClient>(relaxed = true)
        val cache = mockk<LinkCalendarCache>(relaxed = true)
        every { client.state } returns linkState
        every { client.capabilities } returns MutableStateFlow(readyCapabilities)
        every { cache.calendars } returns MutableStateFlow<List<PhoneCalendar>>(emptyList())
        val linkModel = AssistantV3LinkViewModel(client, cache)
        val muted = mutedModel(muted)
        render {
            AssistantMessagesPage(
                state = state,
                viewModel = viewModel,
                onBack = {},
                onOpenMutedChats = onOpenMutedChats,
                linkModel = linkModel,
                mutedModel = muted,
            )
        }
    }

    @Test
    fun `the muted chats row counts the mutes and opens the list without a phone`() {
        linkState.value = LinkState.Unpaired
        var opened = 0
        renderMessages(SettingsUiState(), mockk(relaxed = true), muted = 2, onOpenMutedChats = { opened++ })

        assertTrue(texts().toString(), string(R.string.settings_v3_messages_muted_count, 2) in texts())
        click(string(R.string.settings_v3_messages_muted_manage))

        assertEquals(1, opened)
    }

    @Test
    fun `each segment of the message text setting stores its own mode`() {
        linkState.value = LinkState.Connected(phoneName = "Invented Phone", capabilities = readyCapabilities)
        val viewModel = mockk<SettingsViewModel>(relaxed = true)
        renderMessages(SettingsUiState(), viewModel)

        click(string(R.string.settings_v3_messages_text_on_arrival))
        click(string(R.string.settings_v3_messages_text_never))
        click(string(R.string.settings_v3_messages_text_when_read))

        verifyOrder {
            viewModel.setMessagesTextDisplay(MessageTextDisplay.ON_ARRIVAL)
            viewModel.setMessagesTextDisplay(MessageTextDisplay.NEVER)
            viewModel.setMessagesTextDisplay(MessageTextDisplay.WHEN_READ)
        }
    }

    @Test
    fun `M9 the offline-voice switch offers the Dutch voice download`() {
        val viewModel = mockk<SettingsViewModel>(relaxed = true)
        renderMessages(SettingsUiState(voiceLanguage = "nl", messagesOfflineVoice = true), viewModel)

        click(string(R.string.settings_lang_action_download))

        val chosen = slot<String>()
        verify(exactly = 1) { viewModel.setTtsVoice(capture(chosen)) }
        verify(exactly = 1) { viewModel.downloadTtsVoice(chosen.captured) }
        assertTrue(
            "the offered voice speaks Dutch: ${chosen.captured}",
            TtsVoiceCatalog.ALL.single { it.id == chosen.captured }.speaks(VoiceLanguage.NL),
        )
    }

    @Test
    fun `M9 no download is offered once the chosen voice is on the car`() {
        val voice = TtsVoiceCatalog.ALL.first { it.speaks(VoiceLanguage.NL) }
        renderMessages(
            SettingsUiState(
                voiceLanguage = "nl",
                messagesOfflineVoice = true,
                ttsVoice = voice.id,
                ttsReadyVoices = setOf(voice.id),
            ),
            mockk(relaxed = true),
        )

        assertFalse(string(R.string.settings_lang_action_download) in texts())
    }

    @Test
    fun `M7 the BYDMate Link explanation is shown only while no phone is paired`() {
        linkState.value = LinkState.Disconnected
        renderMessages(SettingsUiState(), mockk(relaxed = true))
        assertFalse(string(R.string.settings_v3_phone_link_where) in texts())
        assertFalse(string(R.string.settings_v3_phone_link_about) in texts())

        linkState.value = LinkState.Unpaired
        settle()

        assertTrue(string(R.string.settings_v3_phone_link_where) in texts())
        assertTrue(string(R.string.settings_v3_phone_link_about) in texts())
    }

    @Test
    fun `a connected phone states its message access once`() {
        linkState.value = LinkState.Connected(phoneName = "Invented Phone", capabilities = readyCapabilities)
        renderMessages(SettingsUiState(), mockk(relaxed = true))

        assertEquals(1, texts().count { it == string(R.string.settings_v3_messages_requirement_title) })
    }

    // --- Phone link page ---

    private fun renderPhoneLink(): SettingsPhoneLinkViewModel {
        val client = mockk<LinkClient>(relaxed = true)
        val pairingManager = mockk<LinkPairingManager>(relaxed = true)
        val pairingStore = mockk<LinkPairingStore>(relaxed = true)
        val cache = mockk<LinkCalendarCache>(relaxed = true)
        val debugOptions = mockk<LinkDebugOptions>(relaxed = true)
        val router = mockk<LinkBackendRouter>(relaxed = true)
        every { client.state } returns linkState
        every { client.capabilities } returns MutableStateFlow(LinkCapabilities.empty())
        every { pairingManager.state } returns pairingState
        every { pairingStore.record() } returns LinkPairingRecord(ByteArray(16), "Invented Phone", "AA:BB:CC:DD:EE:FF")
        every { cache.events } returns MutableStateFlow<List<PhoneEvent>>(emptyList())
        every { debugOptions.useTcp } returns MutableStateFlow(false)
        every { router.fakeActive } returns MutableStateFlow(false)
        val viewModel = SettingsPhoneLinkViewModel(
            client = client,
            pairingManager = pairingManager,
            connectionManager = mockk<LinkConnectionManager>(relaxed = true),
            pairingStore = pairingStore,
            calendarCache = cache,
            settings = mockk<AssistantSettings>(relaxed = true),
            debugOptions = debugOptions,
            router = router,
            linkScope = CoroutineScope(Dispatchers.Unconfined),
        )
        render { SettingsPhoneLinkPage(onBack = {}, viewModel = viewModel) }
        return viewModel
    }

    @Test
    fun `M4 the last link problem shows while disconnected and not while connected`() {
        LinkLog.record(LinkLog.Entry(atMs = 1L, op = "connect", direction = "local", reason = "connect_failed"))
        val problem = string(linkProblemTextRes("connect_failed"))
        linkState.value = LinkState.Disconnected
        renderPhoneLink()
        assertTrue(texts().toString(), problem in texts())

        linkState.value = LinkState.Connected(phoneName = "Invented Phone", capabilities = LinkCapabilities.empty())
        settle()

        assertFalse(problem in texts())
    }

    @Test
    fun `L2 unpairing is offered only while a phone is paired`() {
        linkState.value = LinkState.Disconnected
        renderPhoneLink()
        assertTrue(string(R.string.settings_phonelink_unpair_button) in texts())

        linkState.value = LinkState.Unpaired
        settle()

        assertFalse(string(R.string.settings_phonelink_unpair_button) in texts())
    }

    @Test
    fun `M5 while waiting for the phone the code stays visible under a waiting title`() {
        linkState.value = LinkState.Unpaired
        val viewModel = renderPhoneLink()
        pairingState.value = LinkPairingState.ShowCode("Invented Phone", "Invented Phone", "123 456")
        settle()

        viewModel.confirmPairing()
        pairingState.value = LinkPairingState.WaitingForPhone
        settle()

        assertTrue(texts().toString(), "123 456" in texts())
        assertTrue(string(R.string.settings_phonelink_pair_waiting) in texts())
        assertFalse(string(R.string.settings_phonelink_pair_code_title) in texts())
    }

    // --- Narrow rows ---

    @Test
    fun `a status row keeps its text readable beside a long button on a split screen`() {
        render(NARROW_PANE_DP) {
            SettingStatusRow(
                title = "Phone message access",
                description = "Granted on the phone",
                ok = true,
                buttonLabel = "Open the phone link page",
                onClick = {},
            )
        }

        assertReadable("Phone message access")
        assertReadable("Granted on the phone")
    }

    @Test
    fun `a value row keeps its title readable beside a long value on a split screen`() {
        render(NARROW_PANE_DP) {
            SettingValueRow(
                title = "Calendar for new events",
                value = "Family calendar shared with everyone at home",
                onClick = {},
            )
        }

        assertReadable("Calendar for new events")
    }

    private fun assertReadable(label: String) {
        val size = nodes().single { it.text() == label }.size
        assertTrue("$label is ${size.width} px wide and ${size.height} px high", size.width > 60 && size.height < 100)
    }

    // --- Chip rows ---

    @Test
    fun `M1 every chip option is on screen on a wide and on a narrow row`() {
        val options = (1..8).map { "Navigatie-app nummer $it" }
        for (widthDp in listOf(700, 360)) {
            var selected = -1
            render(widthDp) {
                SettingChipRow(
                    title = "Navigatie",
                    options = options,
                    selectedIndex = 0,
                    onSelect = { selected = it },
                )
            }
            for (label in options) {
                val node = nodes().single { it.text() == label }
                val visible = node.boundsInRoot
                assertTrue("$label is clipped at $widthDp dp", node.size.width > 0 && visible.width >= node.size.width - 1)
                assertTrue("$label runs past the row at $widthDp dp", visible.right <= widthDp)
            }
            click(options.last())
            assertEquals(options.lastIndex, selected)
            closeScreen()
        }
    }
}

/** Width of a settings card when BYDMate has half of the car screen. */
private const val NARROW_PANE_DP = 190
