package com.bydmate.app.ui.assistant.strip

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.ui.theme.BYDMateTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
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
 * The mute control as drawn (plan message-text-display-and-muting, section 3), read through the
 * semantics tree at mdpi, so one pixel is one dp.
 *
 * Adversary angles: a tile wired to another duration or side, a target too small to hit while
 * driving, long message text growing without limit, a narrow strip losing the mute control.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w1280dp-h4000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StripMuteViewsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var controller: ActivityController<ComponentActivity>? = null
    private val frameClock = BroadcastFrameClock()
    private var scope: CoroutineScope? = null
    private var recomposer: Recomposer? = null
    private val taps = mutableListOf<String>()

    @Before
    fun setUp() {
        LocalePreferences(context).setLanguage("en")
    }

    @After
    fun tearDown() {
        closeScreen()
    }

    private fun closeScreen() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        recomposer?.cancel()
        scope?.cancel()
    }

    private fun stripView(panel: MuteScope? = null, text: String? = null) = StripView(
        kind = VisibleStripKind.MESSAGE,
        sender = "Anna",
        app = "WhatsApp",
        count = 2,
        extra = 0,
        time = "14:05",
        hasPlay = true,
        playEnabled = true,
        hasCallBack = false,
        countdown = CardCountdown(20_000L, 20_000L, paused = false, counting = true),
        presentationId = 1L,
        startedAtMs = 0L,
        hasMute = true,
        mutePanel = panel,
        text = text?.let(::StripText),
    )

    private fun render(view: StripView, widthDp: Int = 800, isPanelAbove: Boolean = false) {
        closeScreen()
        val started = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = started
        val dispatcher = Handler(Looper.getMainLooper()).asCoroutineDispatcher() + frameClock
        val composer = Recomposer(dispatcher)
        recomposer = composer
        scope = CoroutineScope(dispatcher).also { it.launch { composer.runRecomposeAndApplyChanges() } }
        val presentation = StripPresentation(view, stripLabels(context, view), CardTextSize.STANDARD, isPanelAbove)
        val actions = StripMuteActions(
            onPanelToggle = { taps += "panel" },
            onScopeSelect = { taps += "scope $it" },
            onMute = { who, duration -> taps += "mute $who $duration" },
        )
        started.get().setContent(parent = composer) {
            BYDMateTheme {
                Box(Modifier.width(widthDp.dp)) {
                    StripViews(presentation, { 1f }, onAction = {}, onClose = {}, muteActions = actions)
                }
            }
        }
        repeat(5) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            frameClock.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view !is ViewGroup) return null
        return (0 until view.childCount).firstNotNullOfOrNull { findRoot(view.getChildAt(it)) }
    }

    private fun nodes(): List<SemanticsNode> {
        val root = requireNotNull(findRoot(controller!!.get().window.decorView)) { "nothing was composed" }
        val found = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            found += node
            node.children.forEach(::walk)
        }
        walk(root.semanticsOwner.unmergedRootSemanticsNode)
        return found
    }

    private fun SemanticsNode.text(): String? =
        config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun SemanticsNode.subtree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.subtree() }

    /** What a driver reads or a screen reader says for a control. */
    private fun SemanticsNode.label(): String {
        val all = subtree()
        return all.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() }
            ?: all.mapNotNull { it.text() }.joinToString(" ")
    }

    private fun controls(): List<SemanticsNode> =
        nodes().filter { it.config.getOrNull(SemanticsActions.OnClick) != null }

    private fun control(label: String): SemanticsNode = controls().single { it.label() == label }

    private fun click(label: String) {
        control(label).config[SemanticsActions.OnClick].action!!.invoke()
    }

    /** The row of duration tiles: every control below the who switch, left to right. */
    private fun tiles(): List<SemanticsNode> {
        val switchBottom = control("Everyone").boundsInRoot.bottom
        return controls().filter { it.boundsInRoot.top >= switchBottom }.sortedBy { it.boundsInRoot.left }
    }

    private fun assertTargets(width: Int) {
        for (node in controls()) {
            val size = node.size
            assertTrue("${node.label()} is ${size.width} x ${size.height}", size.width >= 76 && size.height >= 76)
            val bounds = node.boundsInRoot
            assertTrue("${node.label()} is cut off: $bounds", bounds.left >= 0f && bounds.right <= width)
        }
    }

    @Test
    fun `the main part mutes this chat for the trip and the arrow only toggles the panel`() {
        render(stripView())

        click(MAIN)
        click(OPEN)

        assertEquals(listOf("mute CHAT TRIP", "panel"), taps)
    }

    @Test
    fun `the chat side offers one hour, four hours, twelve hours and always, each for this chat`() {
        render(stripView(panel = MuteScope.CHAT))

        assertEquals(listOf("1 hour", "4 hours", "12 hours", "Always"), tiles().map { it.label() })
        tiles().forEach { it.config[SemanticsActions.OnClick].action!!.invoke() }

        assertEquals(
            listOf(MuteDuration.ONE_HOUR, MuteDuration.FOUR_HOURS, MuteDuration.TWELVE_HOURS, MuteDuration.ALWAYS)
                .map { "mute CHAT $it" },
            taps,
        )
    }

    @Test
    fun `the everyone side offers trip, one, four and twelve hours and never always`() {
        render(stripView(panel = MuteScope.EVERYONE))

        assertEquals(listOf("Trip", "1 hour", "4 hours", "12 hours"), tiles().map { it.label() })
        tiles().forEach { it.config[SemanticsActions.OnClick].action!!.invoke() }

        assertEquals(
            listOf(MuteDuration.TRIP, MuteDuration.ONE_HOUR, MuteDuration.FOUR_HOURS, MuteDuration.TWELVE_HOURS)
                .map { "mute EVERYONE $it" },
            taps,
        )
    }

    @Test
    fun `the switch names the chat and everyone, marks the chosen side and reports a tap`() {
        render(stripView(panel = MuteScope.EVERYONE))
        fun selected(label: String) =
            control(label).subtree().firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Selected) }

        assertEquals(false, selected("Anna"))
        assertEquals(true, selected("Everyone"))
        click("Anna")
        click("Everyone")

        assertEquals(listOf("scope CHAT", "scope EVERYONE"), taps)
    }

    @Test
    fun `every target is at least 76 dp on wide and narrow strips with the panel open`() {
        for (width in listOf(800, 640, 500)) {
            for (who in MuteScope.entries) {
                render(stripView(panel = who), widthDp = width)

                assertEquals("play, main, arrow, close, two sides, four tiles", 10, controls().size)
                assertTargets(width)
            }
        }
    }

    @Test
    fun `a narrow strip keeps the mute icon with its description and drops only the word`() {
        render(stripView(), widthDp = 800)
        assertTrue(nodes().any { it.text() == "Trip" })

        render(stripView(), widthDp = 500)

        assertTrue(nodes().none { it.text() == "Trip" })
        click(MAIN)
        assertEquals(listOf("mute CHAT TRIP"), taps)
        assertTargets(500)
    }

    private fun SemanticsNode.layout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single()
    }

    /** A message far longer than four rows, told apart by [tag]. */
    private fun longMessage(tag: String) = "$tag " + "on the way to the shop before it closes ".repeat(20)

    @Test
    fun `a single long message takes four rows`() {
        val message = longMessage("only")

        render(stripView(text = message))

        val layout = nodes().single { it.text() == message }.layout()
        assertEquals(4, layout.lineCount)
        assertTrue(layout.isLineEllipsized(3))
    }

    @Test
    fun `long older messages get one ellipsized row each and the newest keeps the rest`() {
        for (count in listOf(2, 3)) {
            val messages = (1..count).map { longMessage("message$it") }

            render(stripView(text = messages.joinToString("\n")))

            val rows = messages.map { message -> nodes().single { it.text() == message } }
            for (older in rows.dropLast(1)) {
                assertEquals("older of $count", 1, older.layout().lineCount)
                assertTrue("older of $count", older.layout().isLineEllipsized(0))
            }
            assertEquals("newest of $count", 4 - (count - 1), rows.last().layout().lineCount)
            assertEquals("oldest on top", rows.map { it.boundsInRoot.top }.sorted(), rows.map { it.boundsInRoot.top })
        }
    }

    @Test
    fun `a long older message never hides a short newest one`() {
        val older = longMessage("older")

        render(stripView(text = "$older\nnewest one"))

        val newest = nodes().single { it.text() == "newest one" }
        assertEquals(1, newest.layout().lineCount)
        assertTrue(newest.size.height > 0 && newest.boundsInRoot.height >= newest.size.height)
        assertTrue(newest.boundsInRoot.top >= nodes().single { it.text() == older }.boundsInRoot.bottom)
    }

    @Test
    fun `message text is drawn only when given`() {
        render(stripView())
        val without = nodes().mapNotNull { it.text() }

        render(stripView(text = "on my way"))

        assertEquals(without + "on my way", nodes().mapNotNull { it.text() })
    }

    @Test
    fun `the panel opens below the strip, or above it in a bottom slot`() {
        for (isAbove in listOf(false, true)) {
            render(stripView(panel = MuteScope.CHAT), isPanelAbove = isAbove)

            val header = control(CLOSE_PANEL).boundsInRoot
            for (label in listOf("Everyone", "Always")) {
                val panel = control(label).boundsInRoot
                val onItsSide = if (isAbove) panel.bottom <= header.top else panel.top >= header.bottom
                assertTrue("$label at $panel, header at $header, above=$isAbove", onItsSide)
            }
        }
    }

    private companion object {
        const val MAIN = "Mute this chat for the trip"
        const val OPEN = "Mute options"
        const val CLOSE_PANEL = "Close mute options"
    }
}
