package com.bydmate.app.assistant.ports

/** One installed navigation app the driver can name. */
data class NavigatorApp(val label: String, val packageName: String)

/**
 * Resolves navigation apps for the offline "open the navigator" command and explicit
 * `navigate.app` requests (Section 4.13).
 */
interface NavigatorAppsPort {
    /** Package names to launch for the configured navigator (`route_navigator`), in preference order. */
    suspend fun configuredPackages(): List<String>

    /** Installed navigation apps, for resolving a driver-named app. */
    suspend fun installedApps(): List<NavigatorApp>
}
