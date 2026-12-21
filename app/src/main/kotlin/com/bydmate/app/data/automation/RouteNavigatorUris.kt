package com.bydmate.app.data.automation

import android.net.Uri
import com.bydmate.app.navdata.NavPackages

/**
 * Deep links of the map apps the `navigate` action can open (#190, #200, #305): Google Maps
 * (default), Yandex Navigator, 2GIS, Yandex Maps or Waze, chosen by the user in settings.
 *
 * The two schemes disagree on everything except the intent action: Yandex takes named `lat`/`lon`
 * parameters, 2GIS takes a path segment with the LONGITUDE first. Keeping both shapes here means
 * the dispatcher branches once on the app and never on the coordinate order.
 */
object RouteNavigatorUris {

    /** SharedPreferences file the voice/agent settings already live in. */
    const val PREFS_NAME = "voice"
    const val KEY_ROUTE_NAVIGATOR = "route_navigator"

    /** Preference key of the Google Maps multi-stop strategy (D2.0, [GoogleMultistopMode]). */
    const val KEY_GOOGLE_MULTISTOP_MODE = "google_multistop_mode"

    const val YANDEX = "yandex"
    const val DGIS = "dgis"

    /**
     * Third settings value (#200): the same yandexmaps:// dialect that `app="maps"` reaches
     * per-command (see below) is now also a persisted "Навигатор для маршрутов" choice, so
     * routes/search/points without an explicit `app` land here too.
     */
    const val MAPS = "maps"

    /** Fourth settings value (#305): Waze, `waze://` with the latitude first. */
    const val WAZE = "waze"

    /**
     * Default since the assistant integration: the sideloaded Google Maps. It speaks the documented
     * universal `maps/dir` URL rather than a proprietary scheme, which is what makes waypoints and
     * hands-free guidance start possible at all.
     */
    const val GOOGLE = "google"

    /**
     * Stock Google Maps package. The sideloaded ungoogled variant is
     * [NavPackages.GOOGLE_MAPS_MICROG]; callers that launch or probe use
     * [NavPackages.GOOGLE_MAPS_ORDERED] so the altered build wins when both are installed.
     */
    const val GOOGLE_PACKAGE = NavPackages.GOOGLE_MAPS_ORIGINAL

    const val YANDEX_PACKAGE = "ru.yandex.yandexnavi"
    const val DGIS_PACKAGE = "ru.dublgis.dgismobile"
    const val WAZE_PACKAGE = "com.waze"

    /** Log/diagnostic names of the three deep links. */
    const val MODE_SEARCH = "search"
    const val MODE_SHOW = "show"
    const val MODE_ROUTE = "route"

    /**
     * Stored value normalised. Unset or unknown now means Google Maps — it became the default with
     * the assistant integration. An explicitly stored value always wins, so a driver who chose
     * Yandex Navigator, Yandex Maps, 2GIS or Waze keeps it.
     */
    fun normalize(value: String?): String = when (value) {
        YANDEX -> YANDEX
        DGIS -> DGIS
        MAPS -> MAPS
        WAZE -> WAZE
        else -> GOOGLE
    }

    /**
     * Static package of a navigator selection for logs and non-Google callers. Google Maps has two
     * variants resolved at runtime — launch/probe callers must use [NavPackages.googleMapsPackage]
     * or [NavPackages.GOOGLE_MAPS_ORDERED]; the Google result here is the stock package.
     */
    fun packageOf(navigator: String): String = when (normalize(navigator)) {
        GOOGLE -> GOOGLE_PACKAGE
        DGIS -> DGIS_PACKAGE
        WAZE -> WAZE_PACKAGE
        else -> YANDEX_PACKAGE
    }

    /**
     * Packages «навигатор» launches, tried in order (#334, #416): the app chosen in «Навигатор для
     * маршрутов» ([chosen] is the stored value) — for Google Maps the sideloaded ungoogled build
     * before stock Google Maps — then the Yandex Navigator, so a chosen app that is not installed
     * falls back the way routes do.
     */
    fun launchPackages(chosen: String?): List<String> = when (val navigator = normalize(chosen)) {
        GOOGLE -> NavPackages.GOOGLE_MAPS_ORDERED
        MAPS -> NavPackages.YANDEX_MAPS.toList()
        DGIS, WAZE -> listOf(packageOf(navigator))
        else -> emptyList()
    } + YANDEX_PACKAGE

    /** Free-text search on the map ("найди кафе"). */
    fun search(navigator: String, query: String): String = when (normalize(navigator)) {
        GOOGLE -> "https://www.google.com/maps/search/?api=1&query=${Uri.encode(query)}"
        DGIS -> "dgis://2gis.ru/search/${Uri.encode(query)}"
        WAZE -> "waze://?q=${Uri.encode(query)}"
        else -> "yandexnavi://map_search?text=${Uri.encode(query)}"
    }

    /** Pin without a route. [label] is the pin caption — Yandex only, the 2GIS and Waze links take none. */
    fun showPoint(navigator: String, lat: Double, lon: Double, label: String?): String = when (normalize(navigator)) {
        GOOGLE -> "https://www.google.com/maps/@?api=1&map_action=map&center=$lat,$lon&zoom=14"
        DGIS -> "dgis://2gis.ru/geo/$lon,$lat"
        WAZE -> "waze://?ll=$lat,$lon"
        else -> buildString {
            append("yandexnavi://show_point_on_map?lat=$lat&lon=$lon&zoom=14")
            if (label != null) append("&desc=${Uri.encode(label)}")
        }
    }

    /** Car route to the point. */
    fun route(navigator: String, lat: Double, lon: Double): String = when (normalize(navigator)) {
        GOOGLE -> "https://www.google.com/maps/dir/?api=1&destination=$lat,$lon&travelmode=driving&dir_action=navigate"
        DGIS -> "dgis://2gis.ru/routeSearch/rsType/car/to/$lon,$lat"
        WAZE -> "waze://?ll=$lat,$lon&navigate=yes"
        else -> "yandexnavi://build_route_on_map?lat_to=$lat&lon_to=$lon"
    }

    /**
     * Waze's own saved Home or Work, route started (#334). [shortcut] is "home" or "work", the
     * two favorites Waze's public deep-link docs name.
     */
    fun wazeFavorite(shortcut: String): String = "waze://?favorite=$shortcut&navigate=yes"

    /**
     * Yandex Maps' own dialect (#200), reached either per command with `app="maps"` or, since
     * the setting grew a third value, when [MAPS] is the chosen navigator — Maps is a separate
     * app from the Navigator and speaks `yandexmaps://`. The route form leaves the start point
     * empty (`rtext=~to`, "from me"); that form is absent from Yandex' public docs but is what
     * current Maps builds honour.
     */
    fun mapsSearch(query: String): String = "yandexmaps://maps.yandex.ru/?text=${Uri.encode(query)}"

    /** Pin without a route. The `pt` dialect carries no caption, so the label stays in the log. */
    fun mapsShowPoint(lat: Double, lon: Double): String = "yandexmaps://maps.yandex.ru/?pt=$lat,$lon&z=14"

    fun mapsRoute(lat: Double, lon: Double): String = "yandexmaps://maps.yandex.ru/?rtext=~$lat,$lon&rtt=auto"
}

/**
 * Google Maps multi-stop strategy (`google_multistop_mode`, D2.0). [LEGS] lets Maps guide one
 * stop at a time and starts the next leg automatically; [NATIVE] opens the multi-stop preview
 * and presses Maps' Start button through the accessibility service.
 */
enum class GoogleMultistopMode(val wire: String) {
    LEGS("legs"),
    NATIVE("native");

    companion object {
        /** Maps a stored wire value case-insensitively to a mode; blank or unknown values yield [LEGS]. */
        fun fromWire(value: String?): GoogleMultistopMode =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: LEGS
    }
}
