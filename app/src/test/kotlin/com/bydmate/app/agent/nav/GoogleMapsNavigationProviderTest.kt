package com.bydmate.app.agent.nav

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.navdata.NavPackages
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * U1: the Google provider pins its launch to the installed Maps variants in preference order,
 * driven by the real [GoogleMapsPackageResolver] probe. Robolectric because the universal URL
 * builder encodes through android.net.Uri and the probe reads the package manager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoogleMapsNavigationProviderTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val googlePackages = GoogleMapsPackageResolver(app)
    private val launched = mutableListOf<Pair<String, String?>>()
    private var accept: (String?) -> Boolean = { true }
    private val launcher = NavigationUriLauncher { uri, pkg ->
        launched += uri to pkg
        accept(pkg)
    }
    private val state = NavigationStateStore()
    private val provider = GoogleMapsNavigationProvider(launcher, state, googlePackages)

    @Test fun `start with both variants installed launches the microG build`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_MICROG), launched.map { it.second })
    }

    @Test fun `start with only stock installed launches stock`() = runTest {
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_ORIGINAL), launched.map { it.second })
    }

    @Test fun `start with only microG installed launches microG`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_MICROG), launched.map { it.second })
    }

    @Test fun `start with neither variant installed fails as not installed`() = runTest {
        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Failed, was $result", result is NavigationResult.Failed)
        assertEquals("google_maps_not_installed", (result as NavigationResult.Failed).reason)
        assertTrue("no launch may be attempted, was $launched", launched.isEmpty())
    }

    @Test fun `start fails as launch failed when every installed variant refuses`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)
        accept = { false }

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Failed, was $result", result is NavigationResult.Failed)
        assertEquals("google_maps_launch_failed", (result as NavigationResult.Failed).reason)
        assertEquals(
            "every installed variant must be attempted in preference order",
            listOf(NavPackages.GOOGLE_MAPS_MICROG, NavPackages.GOOGLE_MAPS_ORIGINAL),
            launched.map { it.second },
        )
    }

    @Test fun `start falls through to stock when microG refuses the intent`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)
        accept = { pkg -> pkg != NavPackages.GOOGLE_MAPS_MICROG }

        val result = provider.execute(NavigationCommand.Start("55.75,37.62", emptyList()))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(
            "preference order must be tried in order",
            listOf(NavPackages.GOOGLE_MAPS_MICROG, NavPackages.GOOGLE_MAPS_ORIGINAL),
            launched.map { it.second },
        )
    }

    @Test fun `add stop reissues the route pinned to microG`() = runTest {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        val result = provider.execute(NavigationCommand.AddStop(null, "Казань", listOf("Роснефть, Мира 5")))

        assertTrue("expected Ok, was $result", result is NavigationResult.Ok)
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_MICROG), launched.map { it.second })
    }

    /** The probe is `getLaunchIntentForPackage`, so the shadow needs a launcher activity. */
    private fun install(pkg: String) {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(ComponentName(pkg, "$pkg.Main"))
        pm.addIntentFilterForActivity(
            ComponentName(pkg, "$pkg.Main"),
            IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }
}
