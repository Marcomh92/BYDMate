package com.bydmate.app.media

import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.navdata.NavPackages
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D2.4 finder: the Google Maps Start button is matched only inside a Google Maps package
 * window, by view id or by localized Start text, and only a visible clickable node (or its
 * clickable ancestor) is ever pressed. Mirrors the NaviGoButton node style.
 */
class GoogleMapsStartButtonTest {

    private val googlePkg = NavPackages.GOOGLE_MAPS_ORIGINAL

    @Suppress("LongParameterList") // node builder: one knob per accessibility property varied
    private fun node(
        pkg: String? = googlePkg,
        text: String? = null,
        description: String? = null,
        visibleToUser: Boolean = true,
        clickable: Boolean = true,
        clickResult: Boolean = true,
        parent: AccessibilityNodeInfo? = null,
    ): AccessibilityNodeInfo = mockk {
        every { this@mockk.packageName } returns pkg
        every { this@mockk.text } returns text
        every { this@mockk.contentDescription } returns description
        every { this@mockk.isVisibleToUser } returns visibleToUser
        every { this@mockk.isClickable } returns clickable
        every { this@mockk.parent } returns parent
        every { performAction(AccessibilityNodeInfo.ACTION_CLICK) } returns clickResult
    }

    private fun root(
        pkg: String? = googlePkg,
        byViewId: Map<String, List<AccessibilityNodeInfo>> = emptyMap(),
        byText: List<AccessibilityNodeInfo> = emptyList(),
    ): AccessibilityNodeInfo = mockk {
        every { this@mockk.packageName } returns pkg
        every { findAccessibilityNodeInfosByViewId(any()) } answers {
            byViewId[firstArg<String>()] ?: emptyList()
        }
        every { findAccessibilityNodeInfosByText(any()) } returns byText
    }

    @Test fun `a clicked control counts by id, start navigation description or bare label, not a replay`() {
        fun clicked(id: String? = null, text: String? = null, description: String? = null): Boolean {
            val control = node(text = text, description = description)
            every { control.viewIdResourceName } returns id?.let { "$googlePkg:id/$it" }
            return GoogleMapsStartButton.isStartControl(control)
        }

        assertTrue("directions list id", clicked(id = "start_button_directions_list"))
        assertTrue("navigation id", clicked(id = "navigation_start_button"))
        assertTrue("en description", clicked(description = "Start navigation"))
        assertTrue("nl description", clicked(description = "Navigatie starten"))
        assertTrue("nl bare label", clicked(text = "Starten"))
        assertFalse("simulate", clicked(id = "start_button", text = "Simulate"))
        assertFalse("preview", clicked(id = "start_button", description = "Preview"))
        assertFalse("another control", clicked(id = "cancel_button", text = "Cancel"))
    }

    @Test fun `null root is neither visible nor clickable`() {
        assertFalse(GoogleMapsStartButton.visible(null))
        assertFalse(GoogleMapsStartButton.click(null))
    }

    @Test fun `start button found by view id is visible and clicked`() {
        val button = node()
        val root = root(byViewId = mapOf("$googlePkg:id/start_button" to listOf(button)))

        assertTrue(GoogleMapsStartButton.visible(root))
        assertTrue(GoogleMapsStartButton.click(root))
        verify(exactly = 1) { button.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }

    @Test fun `start button found by english text is clicked`() {
        val button = node(text = "Start")
        val root = root(byText = listOf(button))

        assertTrue(GoogleMapsStartButton.visible(root))
        assertTrue(GoogleMapsStartButton.click(root))
        verify(exactly = 1) { button.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }

    @Test fun `start button found by russian content description is clicked`() {
        val button = node(description = "\u041d\u0430\u0447\u0430\u0442\u044c")
        val root = root(byText = listOf(button))

        assertTrue(GoogleMapsStartButton.visible(root))
        assertTrue(GoogleMapsStartButton.click(root))
    }

    @Test fun `start text is matched trimmed and case-insensitively`() {
        val button = node(text = "  start ")
        val root = root(byText = listOf(button))

        assertTrue(GoogleMapsStartButton.visible(root))
    }

    @Test fun `non-google package window is ignored even with a start label`() {
        val button = node(pkg = "ru.yandex.yandexnavi", text = "Start")
        val root = root(pkg = "ru.yandex.yandexnavi", byText = listOf(button))

        assertFalse(GoogleMapsStartButton.visible(root))
        assertFalse(GoogleMapsStartButton.click(root))
        verify(exactly = 0) { button.performAction(any()) }
    }

    @Test fun `invisible start button is not visible and never clicked`() {
        val button = node(text = "Start", visibleToUser = false)
        val root = root(byText = listOf(button))

        assertFalse(GoogleMapsStartButton.visible(root))
        assertFalse(GoogleMapsStartButton.click(root))
        verify(exactly = 0) { button.performAction(any()) }
    }

    @Test fun `non-clickable start label without a clickable ancestor is ignored`() {
        val button = node(text = "Start", clickable = false)
        val root = root(byText = listOf(button))

        assertFalse(GoogleMapsStartButton.visible(root))
        assertFalse(GoogleMapsStartButton.click(root))
        verify(exactly = 0) { button.performAction(any()) }
    }

    @Test fun `clickable ancestor of the start label is pressed`() {
        val parent = node()
        val label = node(text = "Start", clickable = false, parent = parent)
        val root = root(byText = listOf(label))

        assertTrue(GoogleMapsStartButton.click(root))
        verify(exactly = 1) { parent.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        verify(exactly = 0) { label.performAction(any()) }
    }

    @Test fun `other controls are never matched or clicked`() {
        val cancel = node(text = "Cancel")
        val root = root(byText = listOf(cancel))

        assertFalse(GoogleMapsStartButton.visible(root))
        assertFalse(GoogleMapsStartButton.click(root))
        verify(exactly = 0) { cancel.performAction(any()) }
    }

    @Test fun `a refused press reports false`() {
        val button = node(text = "Start", clickResult = false)
        val root = root(byText = listOf(button))

        assertTrue(GoogleMapsStartButton.visible(root))
        assertFalse(GoogleMapsStartButton.click(root))
    }

    @Test fun `window without a package name is ignored`() {
        val button = node(text = "Start")
        val root = root(pkg = null, byText = listOf(button))

        assertFalse(GoogleMapsStartButton.visible(root))
        assertFalse(GoogleMapsStartButton.click(root))
        verify(exactly = 0) { button.performAction(any()) }
    }
}
