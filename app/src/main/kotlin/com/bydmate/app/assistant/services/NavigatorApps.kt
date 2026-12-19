package com.bydmate.app.assistant.services

import android.content.Context
import android.content.Intent
import android.util.Log
import com.bydmate.app.assistant.ports.NavigatorApp
import com.bydmate.app.assistant.ports.NavigatorAppsPort
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavPackages
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * [NavigatorAppsPort] over the stored navigator preference and the installed navigation apps
 * (Section 4.13): resolves the offline "open the navigator" command and a driver-named
 * `navigate.app` against what is installed.
 *
 * [installedApps] lists only the navigation apps this app can drive (the Google Maps variants,
 * Yandex Navigator, Yandex Maps, 2GIS and Waze) whose launcher activity is present, in that
 * preference order. An unreadable preference falls back to the default navigator packages; a
 * failing package manager reports no installed apps instead of throwing.
 */
@Singleton
class NavigatorApps @Inject constructor(
    @ApplicationContext private val context: Context,
) : NavigatorAppsPort {

    /** Test seam: installed navigation apps; defaults to a launcher query over [KNOWN_NAVIGATORS]. */
    internal var installedAppsProvider: () -> List<NavigatorApp> = { queryInstalledApps() }

    override suspend fun configuredPackages(): List<String> =
        RouteNavigatorUris.launchPackages(storedNavigator())

    override suspend fun installedApps(): List<NavigatorApp> = installedAppsProvider()

    @Suppress("TooGenericExceptionCaught") // an unreadable preference falls back to the default navigator list
    private fun storedNavigator(): String? = try {
        context.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, null)
    } catch (error: Exception) {
        Log.w(TAG, "navigator preference read failed: ${error.javaClass.simpleName}")
        null
    }

    @Suppress("TooGenericExceptionCaught") // a failing package manager lookup reports no installed navigators
    private fun queryInstalledApps(): List<NavigatorApp> = try {
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val labels = packageManager.queryIntentActivities(intent, 0)
            .associate { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }
        KNOWN_NAVIGATORS.mapNotNull { packageName ->
            labels[packageName]?.let { label -> NavigatorApp(label = label, packageName = packageName) }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "installed navigator lookup failed: ${error.javaClass.simpleName}")
        emptyList()
    }

    private companion object {
        const val TAG = "NavigatorApps"

        /** The packages this app drives, in navigator preference order (Google variants first). */
        val KNOWN_NAVIGATORS: List<String> = NavPackages.GOOGLE_MAPS_ORDERED +
            NavPackages.YANDEX_NAVI.toList() + NavPackages.YANDEX_MAPS.toList() +
            listOf(RouteNavigatorUris.DGIS_PACKAGE, RouteNavigatorUris.WAZE_PACKAGE)
    }
}
