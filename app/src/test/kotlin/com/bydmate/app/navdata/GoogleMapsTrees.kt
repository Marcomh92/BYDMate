package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityNodeInfo
import io.mockk.every
import io.mockk.mockk

/** Small mock window trees shaped like the Google Maps screens seen on the car. */
internal object GoogleMapsTrees {

    private const val IDS = "com.google.android.apps.maps:id/"

    @Suppress("LongParameterList") // the node fields a test may set
    fun node(
        cls: String = "FrameLayout",
        id: String? = null,
        text: String? = null,
        desc: String? = null,
        click: Boolean = false,
        pkg: String = NavPackages.GOOGLE_MAPS_ORIGINAL,
        children: List<AccessibilityNodeInfo> = emptyList(),
    ): AccessibilityNodeInfo {
        val node = mockk<AccessibilityNodeInfo>(relaxed = true)
        every { node.className } returns "android.widget.$cls"
        every { node.viewIdResourceName } returns id?.let { IDS + it }
        every { node.text } returns text
        every { node.contentDescription } returns desc
        every { node.isClickable } returns click
        every { node.isVisibleToUser } returns true
        every { node.packageName } returns pkg
        every { node.childCount } returns children.size
        every { node.getChild(any()) } answers { children[firstArg()] }
        every { node.parent } returns null
        every { node.findAccessibilityNodeInfosByViewId(any()) } answers {
            val wanted = firstArg<String>()
            subtree(node).filter { it.viewIdResourceName == wanted }
        }
        children.forEach { child -> every { child.parent } returns node }
        return node
    }

    private fun subtree(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> =
        listOf(node) + (0 until node.childCount).flatMap { subtree(node.getChild(it)) }

    private fun label(text: String) = node("TextView", text = text)

    private fun endpoint(id: String?, text: String) =
        node("EditText", id = id, click = true, children = listOf(label(text)))

    private fun startButton() = node("Button", id = "start_button", desc = "Start navigation", click = true)

    fun previewSingle(destination: String = "Dam 1", pkg: String = NavPackages.GOOGLE_MAPS_ORIGINAL) = node(
        pkg = pkg,
        children = listOf(
            node(
                "LinearLayout", id = "header_container",
                children = listOf(
                    endpoint("directions_startpoint_textbox", "Your location"),
                    endpoint("directions_endpoint_textbox", destination),
                ),
            ),
            startButton(),
        ),
    )

    fun previewMultiStop(finalDestination: String, stopsLabel: String = "2 stops") = node(
        children = listOf(
            node(
                "LinearLayout", id = "header_container",
                children = listOf(
                    node(
                        "LinearLayout",
                        children = listOf(label("Your location"), label(stopsLabel), label(finalDestination)),
                    ),
                ),
            ),
            startButton(),
        ),
    )

    /** The preview with every view id dropped: only its structure is left. */
    fun previewWithoutIds(destination: String = "Dam 1") = node(
        "LinearLayout",
        children = listOf(
            endpoint(null, "Your location"),
            endpoint(null, destination),
            node("HorizontalScrollView"),
        ),
    )

    class PlacePage(
        val root: AccessibilityNodeInfo,
        val directions: AccessibilityNodeInfo,
        val start: AccessibilityNodeInfo,
        val call: AccessibilityNodeInfo,
    )

    fun placePage(prefix: String = "Directions to ", start: String = "Start"): PlacePage {
        val place = "Rijksmuseum, Museumstraat 1"
        val directions = node("Button", desc = prefix + place, click = true)
        val startControl = node("CompoundButton", desc = start, click = true)
        val call = node("CompoundButton", desc = "Call $place", click = true)
        val row = node(
            "RecyclerView",
            children = listOf(directions, startControl, call).map { node("LinearLayout", children = listOf(it)) },
        )
        val card = node(
            "LinearLayout", id = "business_place_card",
            children = listOf(node("TextView", text = "Rijksmuseum", desc = "Rijksmuseum"), label("Art museum")),
        )
        val root = node(children = listOf(node("RelativeLayout", id = "place_page_view", children = listOf(card, row))))
        return PlacePage(root, directions, startControl, call)
    }

    fun guidanceScreen() = node(
        children = listOf(
            node(id = "step_instruction_container", desc = "Head toward Oudkerkhof", click = true),
            node("TextView", id = "navigation_time_remaining_label", text = "35 min", desc = "Time until arrival is 35 min"),
            node("ImageView", desc = "Close navigation", click = true),
        ),
    )
}
