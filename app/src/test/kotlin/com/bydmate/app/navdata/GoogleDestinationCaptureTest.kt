package com.bydmate.app.navdata

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** The capture's gate and click handling; it stamps with the wall clock, so evidence is offset from it. */
@RunWith(RobolectricTestRunner::class)
class GoogleDestinationCaptureTest {

    private val prefs = ApplicationProvider.getApplicationContext<Application>()
        .getSharedPreferences("voice", Context.MODE_PRIVATE)

    @Before fun setUp() {
        NavGuidanceHub.reset()
        GoogleDestinationCapture.reset()
        NavA11yFeed.enabled = false
        setVoice(true)
    }

    @After fun tearDown() {
        NavGuidanceHub.reset()
        GoogleDestinationCapture.reset()
        prefs.edit().clear().commit()
    }

    private fun setVoice(enabled: Boolean) {
        prefs.edit().putBoolean(SettingsRepository.KEY_VOICE_ENABLED, enabled).commit()
    }

    private fun service(root: AccessibilityNodeInfo) = mockk<SteeringWheelKeyService> {
        every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
        every { findNavigatorRoot() } returns root
    }

    private fun event(
        type: Int = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        pkg: String = NavPackages.GOOGLE_MAPS_ORIGINAL,
        source: AccessibilityNodeInfo? = null,
    ) = mockk<AccessibilityEvent> {
        every { packageName } returns pkg
        every { eventType } returns type
        every { this@mockk.source } returns source
        every { text } returns mutableListOf()
        every { contentDescription } returns null
    }

    private fun destinationAfterGuidance(delayMs: Long): String {
        val at = System.currentTimeMillis() + delayMs
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts(remainingDistanceMeters = 3_000),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = at,
        )
        return NavGuidanceHub.snapshot(at).routeFacts.destination
    }

    @Test fun `captures with the HUD feed off and feeds no guidance`() {
        GoogleDestinationCapture.onEvent(service(GoogleMapsTrees.previewSingle()), event())

        val before = NavGuidanceHub.snapshot()
        assertFalse(before.active)
        assertFalse(before.routeFacts.hasData)
        assertEquals("Dam 1", destinationAfterGuidance(1_000))
    }

    @Test fun `does not read the window with the assistant off`() {
        setVoice(false)
        val service = service(GoogleMapsTrees.previewSingle())

        GoogleDestinationCapture.onEvent(service, event())

        verify(exactly = 0) { service.findNavigatorRoot() }
        assertEquals("", destinationAfterGuidance(1_000))
    }

    @Test fun `does not read the window for events of another app`() {
        val service = service(GoogleMapsTrees.previewSingle())

        GoogleDestinationCapture.onEvent(service, event(pkg = "ru.yandex.yandexnavi"))

        verify(exactly = 0) { service.findNavigatorRoot() }
    }

    /** The capture's debounce stamps; rewinding them stands in for time passing. */
    private fun stamp(name: String) =
        GoogleDestinationCapture::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test fun `full tree walks are spaced by 1500 ms, except for a click`() {
        val root = GoogleMapsTrees.previewWithoutIds()
        val service = service(root)
        // Only copying the tree reads a node's class name.
        fun assertWalks(expected: Int, type: Int = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            stamp("lastReadMs").setLong(null, 0L)
            GoogleDestinationCapture.onEvent(service, event(type = type))
            verify(exactly = expected) { root.className }
        }

        assertWalks(1)
        stamp("lastWalkMs").setLong(null, System.currentTimeMillis() - 1_000)
        assertWalks(1)
        assertWalks(2, type = AccessibilityEvent.TYPE_VIEW_CLICKED)
        stamp("lastWalkMs").setLong(null, System.currentTimeMillis() - 1_500)
        assertWalks(3)
    }

    /** A window event once the debounce and the walk spacing have passed. */
    private fun laterRead(service: SteeringWheelKeyService) {
        stamp("lastReadMs").setLong(null, 0L)
        stamp("lastWalkMs").setLong(null, 0L)
        GoogleDestinationCapture.onEvent(service, event())
    }

    /** Makes the hub's sighting a minute old, as after a still screen that sent no events. */
    private fun ageSighting(destination: String) =
        NavGuidanceHub.sightGoogleDestination(destination, System.currentTimeMillis() - 60_000, isPreview = false)

    private fun startClick() = event(
        type = AccessibilityEvent.TYPE_VIEW_CLICKED,
        source = GoogleMapsTrees.node("Button", id = "start_button", click = true),
    )

    @Test fun `a Start click takes the screen read long before as still shown`() {
        val place = "Rijksmuseum, Museumstraat 1"
        val service = service(GoogleMapsTrees.placePage().root)
        GoogleDestinationCapture.onEvent(service, event())
        ageSighting(place)

        GoogleDestinationCapture.onEvent(service, startClick())

        assertEquals(place, destinationAfterGuidance(1_000))
    }

    @Test fun `a due read without a destination screen leaves a later Start click unknown`() {
        val place = "Rijksmuseum, Museumstraat 1"
        val service = service(GoogleMapsTrees.placePage().root)
        GoogleDestinationCapture.onEvent(service, event())
        every { service.findNavigatorRoot() } returns GoogleMapsTrees.guidanceScreen()
        laterRead(service)
        ageSighting(place)

        GoogleDestinationCapture.onEvent(service, startClick())

        assertEquals("", destinationAfterGuidance(1_000))
    }

    @Test fun `a read without the due walk keeps the screen shown`() {
        val service = service(GoogleMapsTrees.previewSingle())
        GoogleDestinationCapture.onEvent(service, event())
        every { service.findNavigatorRoot() } returns GoogleMapsTrees.guidanceScreen()
        stamp("lastReadMs").setLong(null, 0L)
        GoogleDestinationCapture.onEvent(service, event())
        ageSighting("Dam 1")

        GoogleDestinationCapture.onEvent(service, startClick())

        assertEquals("Dam 1", destinationAfterGuidance(1_000))
    }

    @Test fun `a click without a source node is judged by the event's own labels`() {
        data class Click(val text: String?, val description: String?, val isStart: Boolean)
        for (click in listOf(
            Click("Start", null, isStart = true),
            Click(null, "Navigatie starten", isStart = true),
            Click("Simulate", null, isStart = false),
            Click("Share", "Share directions", isStart = false),
        )) {
            NavGuidanceHub.reset()
            GoogleDestinationCapture.reset()
            val service = service(GoogleMapsTrees.previewSingle())
            GoogleDestinationCapture.onEvent(service, event())
            val clicked = event(type = AccessibilityEvent.TYPE_VIEW_CLICKED)
            every { clicked.text } returns listOfNotNull<CharSequence>(click.text).toMutableList()
            every { clicked.contentDescription } returns click.description

            GoogleDestinationCapture.onEvent(service, clicked)

            // Past the window of an unclicked sighting: only a seen start carries the preview.
            assertEquals(click.toString(), if (click.isStart) "Dam 1" else "", destinationAfterGuidance(30_000))
        }
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test fun `an event dropped by the debounce is followed by one settled read`() {
        val service = service(GoogleMapsTrees.previewSingle("Dam 1"))
        GoogleDestinationCapture.onEvent(service, event())
        every { service.findNavigatorRoot() } returns GoogleMapsTrees.previewSingle("Centraal")
        GoogleDestinationCapture.onEvent(service, event())
        GoogleDestinationCapture.onEvent(service, event())
        verify(exactly = 1) { service.findNavigatorRoot() }

        idle(1_500)
        idle(5_000)

        verify(exactly = 2) { service.findNavigatorRoot() }
        assertEquals("Centraal", destinationAfterGuidance(1_000))
    }

    @Test fun `the settled read reads nothing once the assistant is off`() {
        val service = service(GoogleMapsTrees.previewSingle())
        GoogleDestinationCapture.onEvent(service, event())
        setVoice(false)

        idle(1_500)

        verify(exactly = 1) { service.findNavigatorRoot() }
    }

    @Test fun `a click on the place page Start carries the place to late guidance`() {
        val page = GoogleMapsTrees.placePage()
        val service = service(page.root)
        GoogleDestinationCapture.onEvent(service, event())

        GoogleDestinationCapture.onEvent(
            service,
            event(type = AccessibilityEvent.TYPE_VIEW_CLICKED, source = page.start),
        )

        // Past the window of an unclicked sighting.
        assertEquals("Rijksmuseum, Museumstraat 1", destinationAfterGuidance(30_000))
    }
}
