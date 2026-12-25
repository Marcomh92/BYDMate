package com.bydmate.app.data.automation

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavRouteFacts
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #200: `app="maps"` sends the same three navigation kinds to Yandex Maps instead of the
 * default. Anything else, including no value at all, must reach the default — Google Maps
 * since D-NAV-1 — byte-for-byte as the dispatcher builds it today.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ActionDispatcherNavigateMapsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val dispatcher = testDispatcher(context = app, appStrings = com.bydmate.app.util.AppStrings(app))

    private fun actionDef(payload: String) =
        ActionDef(command = "", displayName = "navi", kind = "navigate", payload = payload)

    @Before @After fun resetHub() = NavGuidanceHub.reset()

    @Test fun `route goes to maps from the current position`() = runTest {
        val res = dispatcher.dispatch(actionDef("""{"lat":57.0,"lon":36.0,"app":"maps"}"""), null)
        assertTrue(res.success)
        assertEquals(
            NavigationOutcome("maps", NavigationMode.ROUTE, "57.0,36.0", 57.0, 36.0),
            res.navigation,
        )
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("yandexmaps://maps.yandex.ru/?rtext=~57.0,36.0&rtt=auto", intent.dataString)
        // Not package-pinned: the scheme resolves to whichever store variant is installed.
        assertEquals(null, intent.`package`)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun `search opens the maps search`() = runTest {
        dispatcher.dispatch(actionDef("""{"query":"кафе","app":"maps"}"""), null)
        assertTrue(shadowOf(app).nextStartedActivity.dataString!!
            .startsWith("yandexmaps://maps.yandex.ru/?text="))
    }

    @Test fun `show drops a pin without a route`() = runTest {
        dispatcher.dispatch(actionDef("""{"show":true,"lat":55.75,"lon":37.62,"label":"Кафе","app":"maps"}"""), null)
        assertEquals("yandexmaps://maps.yandex.ru/?pt=55.75,37.62&z=14",
            shadowOf(app).nextStartedActivity.dataString)
    }

    @Test fun `home and work go through the maps shortcut actions`() = runTest {
        dispatcher.dispatch(actionDef("""{"shortcut":"home","app":"maps"}"""), null)
        val intent = shadowOf(app).nextStartedActivity
        assertEquals("ru.yandex.yandexmaps.action.ROUTE_TO_HOME_SHORTCUT", intent.action)
        assertTrue("a Maps package must be pinned, got ${intent.`package`}",
            intent.`package`!!.startsWith("ru.yandex.yandexmaps"))

        dispatcher.dispatch(actionDef("""{"shortcut":"work","app":"maps"}"""), null)
        assertEquals("ru.yandex.yandexmaps.action.ROUTE_TO_WORK_SHORTCUT",
            shadowOf(app).nextStartedActivity.action)
    }

    @Test fun `an unknown shortcut is refused without starting anything`() = runTest {
        val res = dispatcher.dispatch(actionDef("""{"shortcut":"dacha","app":"maps"}"""), null)
        assertFalse(res.success)
        assertEquals(null, shadowOf(app).nextStartedActivity)
    }

    @Test fun `a route without coordinates is refused`() = runTest {
        val res = dispatcher.dispatch(actionDef("""{"app":"maps"}"""), null)
        assertFalse(res.success)
        assertEquals(null, shadowOf(app).nextStartedActivity)
    }

    @Test fun `without the parameter every kind still goes to the default`() = runTest {
        dispatcher.dispatch(actionDef("""{"lat":57.0,"lon":36.0}"""), null)
        assertEquals("https://www.google.com/maps/dir/?api=1&destination=57.0,36.0&travelmode=driving&dir_action=navigate",
            shadowOf(app).nextStartedActivity.dataString)

        dispatcher.dispatch(actionDef("""{"query":"кафе"}"""), null)
        assertTrue(shadowOf(app).nextStartedActivity.dataString!!
            .startsWith("https://www.google.com/maps/search/?api=1&query="))

        dispatcher.dispatch(actionDef("""{"show":true,"lat":55.75,"lon":37.62}"""), null)
        assertEquals("https://www.google.com/maps/@?api=1&map_action=map&center=55.75,37.62&zoom=14",
            shadowOf(app).nextStartedActivity.dataString)

        dispatcher.dispatch(actionDef("""{"shortcut":"home"}"""), null)
        assertEquals("ru.yandex.yandexnavi", shadowOf(app).nextStartedActivity.`package`)
    }

    @Test fun `an unknown app value keeps the default`() = runTest {
        dispatcher.dispatch(actionDef("""{"lat":57.0,"lon":36.0,"app":"navigator"}"""), null)
        assertEquals("https://www.google.com/maps/dir/?api=1&destination=57.0,36.0&travelmode=driving&dir_action=navigate",
            shadowOf(app).nextStartedActivity.dataString)

        dispatcher.dispatch(actionDef("""{"lat":57.0,"lon":36.0,"app":"2gis"}"""), null)
        assertEquals("https://www.google.com/maps/dir/?api=1&destination=57.0,36.0&travelmode=driving&dir_action=navigate",
            shadowOf(app).nextStartedActivity.dataString)
    }

    @Test fun `a Google route link records its label, or unknown without one`() = runTest {
        for ((payload, expected) in listOf(
            """{"lat":57.0,"lon":36.0,"label":"Museumstraat 1"}""" to "Museumstraat 1",
            """{"lat":57.0,"lon":36.0}""" to "",
        )) {
            NavGuidanceHub.reset()
            try {
                // A place browsed just before must not name the launched route.
                NavGuidanceHub.sightGoogleDestination("Browsed place")

                assertTrue(dispatcher.dispatch(actionDef(payload), null).success)

                val at = System.currentTimeMillis()
                NavGuidanceHub.updateRouteFacts(
                    NavRouteFacts(remainingDistanceMeters = 3_000),
                    NavGuidanceHub.GuidanceFamily.GOOGLE,
                    nowMs = at,
                )
                assertEquals(payload, expected, NavGuidanceHub.snapshot(at).routeFacts.destination)
            } finally {
                NavGuidanceHub.reset()
            }
        }
    }

    @Test fun `the shortcut failure text tells the driver what to do`() {
        // Robolectric starts activities happily, so the "no package took it" branch is checked
        // through the string it reports rather than through a simulated refusal.
        val text = app.getString(R.string.navigate_maps_shortcut_failed)
        assertTrue(text.contains("BYDMate"))
    }
}
