package com.bydmate.app.media

import com.bydmate.app.navdata.NavPackages

/** Latest ongoing-notification content from Yandex Navigator, captured passively by
 *  MediaSessionListenerService. The voice agent reads it via the get_route_info tool.
 *  Content is whatever the Navigator renders (remaining distance, next maneuver);
 *  ETA and remaining distance are also available in bigTexts when the parser runs.
 *
 *  The producing package is part of the snapshot so [clear] can tell a removal of the route we are
 *  showing from a removal by a different guidance app: with Google Maps installed alongside, the
 *  second app's notification would otherwise wipe a live Yandex route. */
object NaviRouteHolder {
    data class RouteSnapshot(
        val title: String?,
        val text: String?,
        val subText: String?,
        val postedAtMs: Long,
        val maneuver: String? = null,
        val maneuverDistance: String? = null,
        val street: String? = null,
        val bigTexts: List<String> = emptyList(),
        val maneuverIcon: String? = null,
        /** Package that produced this snapshot; defaults to the Yandex Navigator build. */
        val pkg: String = NAVI_PACKAGE,
    )

    const val NAVI_PACKAGE = "ru.yandex.yandexnavi"

    @Volatile var latest: RouteSnapshot? = null
        private set

    fun update(
        pkg: String,
        title: String?,
        text: String?,
        subText: String?,
        nowMs: Long,
        parsed: NaviNotificationParser.Parsed? = null,
    ) {
        // Only Yandex notifications can be parsed: NaviNotificationParser is built on that
        // notification layout, and a Google Maps notification fed through it would be nonsense.
        if (!NavPackages.isYandex(pkg)) return
        val hasParsed = parsed != null &&
            (parsed.maneuver != null || parsed.distance != null || parsed.bigTexts.isNotEmpty())
        if (title.isNullOrBlank() && text.isNullOrBlank() && subText.isNullOrBlank() && !hasParsed) return
        latest = RouteSnapshot(
            title, text, subText, nowMs,
            maneuver = parsed?.maneuver,
            maneuverDistance = parsed?.distance,
            street = parsed?.street,
            bigTexts = parsed?.bigTexts ?: emptyList(),
            maneuverIcon = parsed?.maneuverResource,
            pkg = pkg,
        )
    }

    /** Drops the snapshot only when it came from [pkg]. A Yandex Maps removal must not wipe the
     *  Navigator's route just because a sibling app cleared its own notification; Google never
     *  produces a snapshot here (its notifications are not parsed). */
    fun clear(pkg: String) {
        if (!NavPackages.isYandex(pkg)) return
        if (latest?.pkg == pkg) latest = null
    }
}
