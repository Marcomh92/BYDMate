package com.bydmate.app.agent.nav

/**
 * Opens a map URI in another app.
 *
 * A port, not a direct `Context.startActivity` call, so a provider can be tested without Android and
 * so the one place that knows about intent flags stays replaceable.
 */
fun interface NavigationUriLauncher {

    /**
     * @param uri the deep link or universal URL to open.
     * @param packageName when set, the intent is pinned to that package, so a handler that is not
     *   the intended app (a browser claiming `https`) cannot take it. Null lets the system choose.
     * @return true when an activity accepted the intent; false when none did or it was refused.
     */
    fun launch(uri: String, packageName: String?): Boolean
}
