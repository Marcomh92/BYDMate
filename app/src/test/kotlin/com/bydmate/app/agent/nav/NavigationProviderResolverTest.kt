package com.bydmate.app.agent.nav

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavPackages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * U1: the resolver drives Google Maps when either Maps variant is installed and falls back to
 * Yandex Navigator when neither is. Robolectric for the real package-manager probe.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class NavigationProviderResolverTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val launched = mutableListOf<Pair<String, String?>>()
    private val launcher = NavigationUriLauncher { uri, pkg ->
        launched += uri to pkg
        true
    }
    private val state = NavigationStateStore()
    private val googlePackages = GoogleMapsPackageResolver(app)
    private val googleMaps = GoogleMapsNavigationProvider(launcher, state, googlePackages)
    private val resolver = NavigationProviderResolver(app, launcher, googleMaps, googlePackages, state)

    @Test fun `resolves the google provider when both variants are installed`() {
        selectNavigator(RouteNavigatorUris.GOOGLE)
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        assertTrue(resolver.resolve() is GoogleMapsNavigationProvider)
    }

    @Test fun `resolves the google provider when only stock is installed`() {
        selectNavigator(RouteNavigatorUris.GOOGLE)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        assertTrue(resolver.resolve() is GoogleMapsNavigationProvider)
    }

    @Test fun `resolves the google provider when only microG is installed`() {
        selectNavigator(RouteNavigatorUris.GOOGLE)
        install(NavPackages.GOOGLE_MAPS_MICROG)

        assertTrue(resolver.resolve() is GoogleMapsNavigationProvider)
    }

    @Test fun `falls back to yandex when neither google variant is installed`() {
        selectNavigator(RouteNavigatorUris.GOOGLE)

        val resolved = resolver.resolve()

        assertTrue(resolved is LegacyNavigationProvider)
        assertEquals(RouteNavigatorUris.YANDEX, resolved.id)
    }

    @Test fun `explicit yandex choice stays on the navigator even with microG installed`() {
        selectNavigator(RouteNavigatorUris.YANDEX)
        install(NavPackages.GOOGLE_MAPS_MICROG)

        val resolved = resolver.resolve()

        assertTrue(resolved is LegacyNavigationProvider)
        assertEquals(RouteNavigatorUris.YANDEX, resolved.id)
    }

    private fun selectNavigator(value: String) {
        app.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, value).commit()
    }

    /** Mirrors ActionDispatcherNavigateTest: the probe needs a launcher activity, not just a package entry. */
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
