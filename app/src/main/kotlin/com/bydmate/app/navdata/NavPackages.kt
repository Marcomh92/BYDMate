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
     * Google Maps is a source for the *feed* only: its guidance panel is read from visible text
     * ([GoogleMapsA11yExtractor]) because it exposes no stable view ids, and its notifications are
     * deliberately not parsed by the Yandex notification parser.
     */
    val GUIDANCE_SOURCES = YANDEX_NAVI + YANDEX_MAPS + GOOGLE_MAPS

    /**
     * Packages whose *notifications* the Yandex parsers understand.
     *
     * Google Maps is deliberately absent: [NaviNotificationParser] and the rich parser are built on
     * the Yandex notification layout, and a Maps notification fed through them yields nonsense that
     * can activate the hub for a route nobody is driving. Google guidance is read from the a11y
     * panel instead ([GoogleMapsA11yExtractor]), never from its notifications.
     */
    val NOTIFICATION_SOURCES = YANDEX_NAVI + YANDEX_MAPS

    /** True for an app whose view ids and notification layout the parsers were built against. */
    fun isYandex(pkg: String): Boolean = pkg in YANDEX_NAVI || pkg in YANDEX_MAPS

    fun isGoogle(pkg: String): Boolean = pkg in GOOGLE_MAPS
}
