package com.bydmate.app.agent.nav

import android.content.Context
import com.bydmate.app.navdata.NavPackages
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Finds the Google Maps package installed on this device.
 *
 * The sideloaded ungoogled build and stock Google Maps may both be present; the altered build wins
 * because it is the one the assistant is meant to drive. Detection is package-manager only — never
 * a car model or firmware branch (DPP-005).
 */
@Singleton
class GoogleMapsPackageResolver @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** The Google Maps package to target now, or null when neither variant is installed. */
    fun installedPackage(): String? = NavPackages.googleMapsPackage(::isInstalled)

    /** Every installed Google Maps variant in preference order; empty when neither is present. */
    fun installedPackages(): List<String> = NavPackages.GOOGLE_MAPS_ORDERED.filter(::isInstalled)

    private fun isInstalled(packageName: String): Boolean =
        context.packageManager.getLaunchIntentForPackage(packageName) != null
}
