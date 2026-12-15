package com.bydmate.app.agent.nav

import android.content.Context
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavPackages
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Chooses the navigation provider to drive.
 *
 * Detection is capability-based only — the stored preference plus what the package manager reports —
 * never the car model or firmware. Google Maps is the default; both the sideloaded ungoogled
 * package and stock Google Maps count, preferring the altered one. A stored preference for Yandex
 * Navigator, Yandex Maps, 2GIS or Waze is honoured, and an uninstalled choice falls back to Yandex
 * Navigator exactly as routes already did.
 */
@Singleton
class NavigationProviderResolver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val launcher: NavigationUriLauncher,
    private val googleMaps: GoogleMapsNavigationProvider,
    private val googlePackages: GoogleMapsPackageResolver,
    private val state: NavigationStateStore,
) {

    /** The provider to execute against right now. */
    fun resolve(): NavigationProvider {
        val chosen = chosen()
        if (chosen == RouteNavigatorUris.GOOGLE) {
            return if (googlePackages.installedPackage() != null) {
                googleMaps
            } else {
                LegacyNavigationProvider(launcher, RouteNavigatorUris.YANDEX, state)
            }
        }
        val effective = if (isInstalledFor(chosen)) chosen else RouteNavigatorUris.YANDEX
        return LegacyNavigationProvider(launcher, effective, state)
    }

    /** The stored navigator preference, normalised (Google Maps when unset). */
    fun chosen(): String {
        val prefs = context.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE)
        return RouteNavigatorUris.normalize(prefs.getString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, null))
    }

    private fun isInstalledFor(navigator: String): Boolean = when (navigator) {
        RouteNavigatorUris.MAPS -> NavPackages.YANDEX_MAPS.any(::isInstalled)
        else -> isInstalled(RouteNavigatorUris.packageOf(navigator))
    }

    private fun isInstalled(packageName: String): Boolean =
        context.packageManager.getLaunchIntentForPackage(packageName) != null
}
