package com.bydmate.app.ui.assistant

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.cards.MessageCardContent
import com.bydmate.app.assistant.cards.MessageCardLine
import com.bydmate.app.assistant.cards.MessageImage
import com.bydmate.app.ui.theme.BYDMateTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * C-5 (plan section 3.2): the message card as the driver sees it, read through its semantics
 * tree.
 *
 * Adversary angles: a line cut off the card, a group or group author not named, a time shown for
 * a message without one, a picture slot left behind after the picture failed, and a dead close
 * button.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w1280dp-h4000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MessageCardViewTest {

    private var controller: ActivityController<ComponentActivity>? = null
    private val frameClock = BroadcastFrameClock()
    private var scope: CoroutineScope? = null
    private var recomposer: Recomposer? = null
    private var heightPx = 0
    private var closes = 0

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

    private fun render(content: MessageCardContent, imageState: CardImageState? = null) {
        closeScreen()
        val started = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = started
        val context = Handler(Looper.getMainLooper()).asCoroutineDispatcher() + frameClock
        val composer = Recomposer(context)
        recomposer = composer
        scope = CoroutineScope(context).also { it.launch { composer.runRecomposeAndApplyChanges() } }
        val image = imageState?.let { mutableStateOf<CardImageState?>(it) }
        started.get().setContent(parent = composer) {
            BYDMateTheme {
                Box(Modifier.width(500.dp)) {
                    AssistantCardView(
                        card = MessageCard("message-card-1", content),
                        ringProgress = { 1f },
                        strings = CardStrings(closeDescription = CLOSE),
                        titleMaxLines = 2,
                        onEntityButton = {},
                        onInfoButton = {},
                        onListRow = {},
                        onConfirmationButton = {},
                        onClose = { closes++ },
                        imageState = image,
                        imageSlotHeight = SLOT.dp,
                        hooks = CardFrameHooks(onMeasured = { heightPx = it.height }),
                    )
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

    private fun texts(): List<String> = nodes().mapNotNull { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    }

    private fun content(
        lines: List<MessageCardLine> = listOf(MessageCardLine("Hello there")),
        sentAtMs: Long = 0L,
        group: String? = null,
        image: MessageImage? = null,
    ) = MessageCardContent("Anna", "WhatsApp", sentAtMs, lines, group = group, image = image)

    @Test
    fun `sender group authors and every text in full are on the card in order`() {
        val long = "word ".repeat(400) + "the end"

        render(
            content(
                lines = listOf(MessageCardLine("first", "Bo"), MessageCardLine(long)),
                group = "Family",
            ),
        )

        assertEquals(listOf("Anna", "Family", "WhatsApp", "Bo", "first", long), texts())
    }

    @Test
    fun `the time is shown beside the app only when the message has one`() {
        render(content(sentAtMs = 3_600_000L))

        val origin = texts().single { it.startsWith("WhatsApp") }

        assertTrue(origin, Regex("WhatsApp · \\d{1,2}:\\d{2}.*").matches(origin))
    }

    @Test
    fun `a picture takes a slot while loading and none once it failed`() {
        render(content())
        val without = heightPx

        render(content(image = MessageImage.Loading), CardImageState.Loading)
        val loading = heightPx
        render(content(image = MessageImage.Loading), CardImageState.Unavailable)
        val failed = heightPx

        assertTrue("loading $loading, without $without", loading >= without + SLOT)
        assertEquals(without, failed)
    }

    @Test
    fun `the close button closes`() {
        render(content())

        val close = nodes().single { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(CLOSE) == true
        }
        var target: SemanticsNode? = close
        while (target != null && target.config.getOrNull(SemanticsActions.OnClick) == null) target = target.parent
        requireNotNull(target).config[SemanticsActions.OnClick].action!!.invoke()

        assertEquals(1, closes)
    }

    private companion object {
        const val CLOSE = "Close card"
        const val SLOT = 120
    }
}
