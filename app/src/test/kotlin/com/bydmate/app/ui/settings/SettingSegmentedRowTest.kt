package com.bydmate.app.ui.settings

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
import androidx.compose.ui.unit.dp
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w1280dp-h4000dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingSegmentedRowTest {

    private var controller: ActivityController<ComponentActivity>? = null
    private val frameClock = BroadcastFrameClock()
    private var scope: CoroutineScope? = null
    private var recomposer: Recomposer? = null
    private val selections = mutableListOf<Int>()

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

    private fun render(widthDp: Int = 1000, selectedIndex: Int = 1, enabled: Boolean = true) {
        closeScreen()
        val started = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller = started
        val dispatcher = Handler(Looper.getMainLooper()).asCoroutineDispatcher() + frameClock
        val composer = Recomposer(dispatcher)
        recomposer = composer
        scope = CoroutineScope(dispatcher).also { it.launch { composer.runRecomposeAndApplyChanges() } }
        started.get().setContent(parent = composer) {
            BYDMateTheme {
                Box(Modifier.width(widthDp.dp)) {
                    SettingSegmentedRow(
                        title = "Show message text",
                        options = OPTIONS,
                        selectedIndex = selectedIndex,
                        onSelect = { selections += it },
                        enabled = enabled,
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

    private fun segments(): List<SemanticsNode> {
        val root = requireNotNull(findRoot(controller!!.get().window.decorView)) { "nothing was composed" }
        val found = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            if (node.config.getOrNull(SemanticsActions.OnClick) != null) found += node
            node.children.forEach(::walk)
        }
        walk(root.semanticsOwner.unmergedRootSemanticsNode)
        // Traversal order follows the z-order, which puts the selected segment last.
        return found.sortedBy { it.boundsInRoot.left }
    }

    private fun SemanticsNode.label(): String =
        config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?: children.joinToString("") { it.label() }

    @Test
    fun `three options in order with the chosen one selected, wide and narrow`() {
        for (width in listOf(1000, 400)) {
            render(widthDp = width, selectedIndex = 2)

            assertEquals(OPTIONS, segments().map { it.label() })
            assertEquals(
                listOf(false, false, true),
                segments().map { it.config[SemanticsProperties.Selected] },
            )
            assertTrue(segments().all { it.boundsInRoot.right <= width && it.size.height >= 48 })
        }
    }

    @Test
    fun `a tap reports the index of the tapped option`() {
        render()

        segments().forEach { it.config[SemanticsActions.OnClick].action!!.invoke() }

        assertEquals(listOf(0, 1, 2), selections)
    }

    @Test
    fun `a gated row disables every option`() {
        render(enabled = false)

        assertEquals(3, segments().size)
        assertTrue(segments().all { SemanticsProperties.Disabled in it.config })
    }

    private companion object {
        val OPTIONS = listOf("On arrival", "When read", "Never")
    }
}
