package com.bydmate.app.navdata

/** Guidance app package variants, grouped by the app whose UI layout we know how to read. */
object NavPackages {
    val YANDEX_NAVI = setOf(
        "ru.yandex.yandexnavi",
        "ru.yandex.yandexnavi.inhouse",
        "ru.yandex.yandexnavi.rustore",
    )

    val YANDEX_MAPS = setOf(
        "ru.yandex.yandexmaps",
        "ru.yandex.yandexmaps.beta",
        "ru.yandex.yandexmaps.inhouse",
        "ru.yandex.yandexmaps.rustore",
    )

    /** The sideloaded ungoogled Google Maps build (microG). */
    const val GOOGLE_MAPS_MICROG = "org.ungoogled.android.apps.maps.microg"

    /** The stock Google Maps package. */
    const val GOOGLE_MAPS_ORIGINAL = "com.google.android.apps.maps"

    /**
     * Google Maps package variants in preference order: the sideloaded ungoogled build wins when
     * both it and the stock app are installed.
     */
    val GOOGLE_MAPS_ORDERED = listOf(GOOGLE_MAPS_MICROG, GOOGLE_MAPS_ORIGINAL)

    /** Both Google Maps variants; navigation is driven through one of them by default (D-NAV-1). */
    val GOOGLE_MAPS = GOOGLE_MAPS_ORDERED.toSet()

    /**
     * Picks the Google Maps package to target from what the package manager reports: the altered
     * microG build first, then stock Google Maps. Returns null when neither variant is installed.
     */
    fun googleMapsPackage(isInstalled: (String) -> Boolean): String? =
        GOOGLE_MAPS_ORDERED.firstOrNull(isInstalled)

    /**
     * All packages treated as guidance sources (a11y feed, notification mirror, HUD).
     *
     * Google Maps is read from visible text ([GoogleMapsA11yExtractor]) because it exposes no
     * stable view ids, and its ongoing navigation notification is parsed by
     * [com.bydmate.app.media.GoogleMapsNotificationParser] for route facts only.
     */
    val GUIDANCE_SOURCES = YANDEX_NAVI + YANDEX_MAPS + GOOGLE_MAPS

    /**
     * Packages whose notifications the listener handles.
     *
     * Yandex Navigator/Maps feed the Yandex parsers and NaviRouteHolder. Google Maps takes a
     * separate dedicated parser ([com.bydmate.app.media.GoogleMapsNotificationParser]) that reads
     * route facts only; it is never fed through the Yandex notification parser, whose layout does
     * not match and would otherwise activate guidance for a route nobody is driving.
     */
    val NOTIFICATION_SOURCES = YANDEX_NAVI + YANDEX_MAPS + GOOGLE_MAPS

    /** True for an app whose view ids and notification layout the parsers were built against. */
    fun isYandex(pkg: String): Boolean = pkg in YANDEX_NAVI || pkg in YANDEX_MAPS

    fun isGoogle(pkg: String): Boolean = pkg in GOOGLE_MAPS
}
