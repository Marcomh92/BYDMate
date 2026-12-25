package com.bydmate.app.media

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.navdata.NavPackages
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * D2.4 finder over small trees shaped like Maps 11.71 `uiautomator` dumps: the directions
 * preview, the place page (which has a "Start" of its own) and screens without known ids.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoogleMapsStartTreeTest {

    private val original = NavPackages.GOOGLE_MAPS_ORIGINAL
    private val microg = NavPackages.GOOGLE_MAPS_MICROG

    @Suppress("LongParameterList") // the node fields a test may set
    private class Spec(
        val id: String? = null,
        val text: String? = null,
        val description: String? = null,
        val clickable: Boolean = false,
        val top: Int = 0,
        val bottom: Int = 10,
        val children: List<Spec> = emptyList(),
    )

    /** A mocked tree with Android's lookup rules: full view id, and case-insensitive text "contains". */
    private class Tree(windowPackage: String, spec: Spec) {
        private val all = mutableListOf<Pair<Spec, AccessibilityNodeInfo>>()
        val root: AccessibilityNodeInfo = build(windowPackage, spec, null)

        fun nodeOf(spec: Spec): AccessibilityNodeInfo = all.first { it.first === spec }.second

        private fun build(pkg: String, spec: Spec, parent: AccessibilityNodeInfo?): AccessibilityNodeInfo {
            val node = mockk<AccessibilityNodeInfo>()
            all += spec to node
            val children = spec.children.map { build(pkg, it, node) }
            every { node.packageName } returns pkg
            every { node.text } returns spec.text
            every { node.contentDescription } returns spec.description
            every { node.className } returns "android.view.View"
            every { node.isClickable } returns spec.clickable
            every { node.isVisibleToUser } returns true
            every { node.parent } returns parent
            every { node.childCount } returns children.size
            every { node.getChild(any()) } answers { children[firstArg()] }
            justRun { node.recycle() }
            every { node.getBoundsInScreen(any()) } answers {
                firstArg<Rect>().set(0, spec.top, 10, spec.bottom)
            }
            every { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } returns true
            every { node.findAccessibilityNodeInfosByViewId(any()) } answers {
                val wanted = firstArg<String>()
                all.filter { it.first.id == wanted }.map { it.second }
            }
            every { node.findAccessibilityNodeInfosByText(any()) } answers {
                val wanted = firstArg<String>()
                all.filter {
                    it.first.text?.contains(wanted, ignoreCase = true) == true ||
                        it.first.description?.contains(wanted, ignoreCase = true) == true
                }.map { it.second }
            }
            return node
        }
    }

    private fun mapsId(name: String, pkg: String = original) = "$pkg:id/$name"

    private fun startButton(resourcePackage: String) = Spec(
        id = mapsId("start_button", resourcePackage),
        description = "Start navigation",
        clickable = true,
        children = listOf(Spec(text = "Start", description = "Start navigation")),
    )

    private val header = Spec(
        id = mapsId("header_container"),
        children = listOf(Spec(text = "Your location"), Spec(text = "2 stops"), Spec(text = "Dam 1, Amsterdam")),
    )

    private fun pressed(tree: Tree, spec: Spec) =
        verify(exactly = 1) { tree.nodeOf(spec).performAction(AccessibilityNodeInfo.ACTION_CLICK) }

    @Test fun `the start id is found under the window package and under the original resource package`() {
        listOf(microg, original).forEach { resourcePackage ->
            // No description or label: only the id can match.
            val button = Spec(id = mapsId("start_button", resourcePackage), clickable = true)
            val tree = Tree(microg, Spec(children = listOf(button)))

            assertTrue(resourcePackage, GoogleMapsStartButton.click(tree.root))
            pressed(tree, button)
        }
    }

    @Test fun `localised start navigation descriptions press the clickable ancestor of the label`() {
        listOf(
            "Start navigation",
            "Navigatie starten",
            "Navigation starten",
            "D\u00e9marrer la navigation",
            "Iniciar navegaci\u00f3n",
            "Avvia navigazione",
            "Iniciar navega\u00e7\u00e3o",
            "\u041d\u0430\u0447\u0430\u0442\u044c \u043d\u0430\u0432\u0438\u0433\u0430\u0446\u0438\u044e",
            "Rozpocznij nawigacj\u0119",
        ).forEach { description ->
            val button = Spec(clickable = true, children = listOf(Spec(description = description)))
            val tree = Tree(original, Spec(children = listOf(button)))

            assertTrue(description, GoogleMapsStartButton.click(tree.root))
            pressed(tree, button)
        }
    }

    @Test fun `a place page Start is refused when only its view ids mark it`() {
        val start = Spec(description = "Start", clickable = true)
        val tree = Tree(original, Spec(children = listOf(Spec(id = mapsId("place_page_view")), start)))

        assertFalse(GoogleMapsStartButton.click(tree.root))
        verify(exactly = 0) { tree.nodeOf(start).performAction(any()) }
    }

    @Test fun `a Start beside a Directions to button is refused without any place page id`() {
        listOf("Directions to Rijksmuseum", "Route naar Rijksmuseum").forEach { directions ->
            val start = Spec(description = "Start", clickable = true, top = 243, bottom = 315)
            val beside = Spec(description = directions, clickable = true, top = 243, bottom = 315)
            val tree = Tree(original, Spec(children = listOf(beside, start)))

            assertFalse(directions, GoogleMapsStartButton.visible(tree.root))
            assertFalse(directions, GoogleMapsStartButton.click(tree.root))
        }
    }

    @Test fun `without directions ids two distinct Start targets are refused`() {
        val tree = Tree(
            original,
            Spec(children = listOf(Spec(text = "Start", clickable = true), Spec(text = "Start", clickable = true))),
        )

        assertFalse(GoogleMapsStartButton.click(tree.root))
    }

    @Test fun `a lone bare Start label is accepted and flagged as label only`() {
        val start = Spec(text = "Start", clickable = true)
        val tree = Tree(original, Spec(children = listOf(start)))

        assertTrue(GoogleMapsStartButton.isBareLabelOnly(tree.root))
        assertTrue(GoogleMapsScreenReader.read(listOf(tree.root)).bareStart)
        assertTrue(GoogleMapsStartButton.click(tree.root))
        pressed(tree, start)
    }

    @Test fun `guidance on screen refuses even a lone Start`() {
        val nav = Spec(id = mapsId("nav_container"))
        val tree = Tree(microg, Spec(children = listOf(nav, Spec(text = "Start", clickable = true))))

        assertFalse(GoogleMapsStartButton.visible(tree.root))
        assertFalse(GoogleMapsStartButton.click(tree.root))
        assertTrue(GoogleMapsScreenReader.read(listOf(tree.root)).guidance)
    }

    @Test fun `no screen text reaches the log or the loggable shape`() {
        val tree = Tree(microg, Spec(children = listOf(header, startButton(original))))

        val screen = GoogleMapsScreenReader.read(listOf(tree.root))
        assertTrue(GoogleMapsStartButton.click(tree.root))

        assertTrue("premise: the header text was read", screen.previewKey!!.contains("Dam 1"))
        assertFalse("a header with a start button is not a bare label", screen.bareStart)
        val logged = ShadowLog.getLogs().filter { it.tag == "RouteStarter" }.map { it.msg }
        assertEquals("premise: the press is logged once", 1, logged.size)
        listOf("Dam 1", "Your location", "2 stops").forEach { secret ->
            (logged + screen.shape).forEach { line -> assertFalse(line, line.contains(secret)) }
        }
    }
}
