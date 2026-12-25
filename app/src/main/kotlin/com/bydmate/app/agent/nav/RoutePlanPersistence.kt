package com.bydmate.app.agent.nav

import android.content.Context
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.data.automation.GoogleMultistopMode
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Storage seam for the assistant's tracked route plan (D4.1), so a process restart keeps the
 * stops the driver asked for without keeping them only in memory.
 *
 * Implementations must not throw: persistence mirrors the in-memory store, which stays
 * authoritative when a read or write fails.
 */
interface RoutePlanPersistence {
    /** The stored route plan, or null when none is stored or the stored entry is unreadable. */
    fun restore(): NavigationStateStore.Route?

    /** Replaces the stored route plan with [route]. */
    fun save(route: NavigationStateStore.Route)

    /** Removes the stored route plan. */
    fun clear()
}

/** Persistence that stores nothing; the default for standalone stores and tests. */
object NoOpRoutePlanPersistence : RoutePlanPersistence {
    override fun restore(): NavigationStateStore.Route? = null

    override fun save(route: NavigationStateStore.Route) = Unit

    override fun clear() = Unit
}

/**
 * [RoutePlanPersistence] over an app-private SharedPreferences file, storing the whole route plan
 * as one JSON document under [KEY_ROUTE_PLAN]. Writes use `apply()`; a missing, corrupt or
 * unreadable entry restores as null instead of crashing, and a failing write is dropped rather
 * than propagated into the route launch. Bound in `AssistantPortsModule` with the application
 * context, which is where its `@Singleton` scope takes effect.
 */
@Singleton
class SharedPrefsRoutePlanPersistence(context: Context) : RoutePlanPersistence {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun restore(): NavigationStateStore.Route? =
        runCatching {
            prefs.getString(KEY_ROUTE_PLAN, null)?.let { RoutePlanCodec.decode(JSONObject(it)) }
        }.getOrNull()

    override fun save(route: NavigationStateStore.Route) {
        val encoded = runCatching { RoutePlanCodec.encode(route).toString() }.getOrNull() ?: return
        runCatching { prefs.edit().putString(KEY_ROUTE_PLAN, encoded).apply() }
    }

    override fun clear() {
        runCatching { prefs.edit().remove(KEY_ROUTE_PLAN).apply() }
    }

    private companion object {
        const val PREFS_NAME = "bydmate_route_plan"
        const val KEY_ROUTE_PLAN = "route_plan_v1"
    }
}

/** JSON codec for the persisted route plan; non-finite coordinates are stored as null. */
@Suppress("TooManyFunctions") // one JSON codec: encode/decode plus per-field target and text scrubbing helpers
private object RoutePlanCodec {

    fun encode(route: NavigationStateStore.Route): JSONObject = JSONObject().apply {
        val persisted = scrubEventRoute(route)
        put("providerId", persisted.providerId)
        put("destination", persisted.destination)
        put("waypoints", JSONArray(persisted.waypoints))
        put("startedAtMs", persisted.startedAtMs)
        putNullable("destinationLat", persisted.destinationLat?.takeIf { it.isFinite() })
        putNullable("destinationLon", persisted.destinationLon?.takeIf { it.isFinite() })
        putNullable("routingQuery", persisted.routingQuery)
        putNullable("currentTarget", persisted.currentTarget?.let(::encodeTarget))
        put("remainingStops", JSONArray().apply { persisted.remainingStops.forEach { put(encodeTarget(it)) } })
        put("strategy", persisted.strategy.wire)
        putNullable("previewDeadlineMs", persisted.previewDeadlineMs)
        putNullable("restoredAtMs", persisted.restoredAtMs)
        putNullable("sourceRef", persisted.sourceRef)
        put("origin", persisted.origin.name)
    }

    fun decode(root: JSONObject): NavigationStateStore.Route = scrubEventRoute(
        NavigationStateStore.Route(
            providerId = root.getString("providerId"),
            destination = root.getString("destination"),
            waypoints = root.optJSONArray("waypoints").toStringList(),
            startedAtMs = root.getLong("startedAtMs"),
            destinationLat = root.nullableDouble("destinationLat"),
            destinationLon = root.nullableDouble("destinationLon"),
            routingQuery = root.nullableString("routingQuery"),
            currentTarget = root.optJSONObject("currentTarget")?.let(::decodeTarget),
            remainingStops = root.optJSONArray("remainingStops").toTargetList(),
            strategy = GoogleMultistopMode.fromWire(root.optString("strategy")),
            previewDeadlineMs = root.nullableLong("previewDeadlineMs"),
            restoredAtMs = root.nullableLong("restoredAtMs"),
            sourceRef = root.nullableString("sourceRef"),
            origin = ContentOrigin.entries.firstOrNull { it.name == root.optString("origin") }
                ?: ContentOrigin.CAR,
        ),
    )

    /**
     * O-3 and D-9: a calendar-event route ([NavigationStateStore.Route.sourceRef] set) never
     * persists the appointment's title or address — only coordinates survive: the destination
     * becomes the neutral [APPOINTMENT_ROUTE_LABEL]. A phone-originated route ([NavigationStateStore.Route.origin]
     * non-car) similarly never persists its contact/phone text and gets the neutral
     * [DESTINATION_ROUTE_LABEL]. The routing query is dropped and every stop target keeps its
     * coordinates with neutral label/routing text. Applied on both save and restore so an older
     * build's stored plan is scrubbed on read as well.
     */
    private fun scrubEventRoute(route: NavigationStateStore.Route): NavigationStateStore.Route {
        val isEvent = route.sourceRef != null
        if (!isEvent && !route.origin.isPhoneContent) return route
        val label = if (isEvent) APPOINTMENT_ROUTE_LABEL else DESTINATION_ROUTE_LABEL
        return route.copy(
            destination = label,
            waypoints = route.waypoints.map { waypoint ->
                if (parseRouteCoordinates(waypoint) != null) waypoint else label
            },
            routingQuery = null,
            currentTarget = route.currentTarget?.let { scrubTarget(it, label) },
            remainingStops = route.remainingStops.map { scrubTarget(it, label) },
            origin = ContentOrigin.PHONE.merge(route.origin),
        )
    }

    private fun scrubTarget(
        target: NavigationStateStore.RouteTarget,
        label: String,
    ): NavigationStateStore.RouteTarget {
        val coords = target.takeIf { it.lat != null && it.lon != null && it.lat.isFinite() && it.lon.isFinite() }
            ?.let { "${it.lat},${it.lon}" }
            .orEmpty()
        return target.copy(label = label, routingText = coords)
    }

    private fun encodeTarget(target: NavigationStateStore.RouteTarget): JSONObject = JSONObject().apply {
        put("label", target.label)
        put("routingText", target.routingText)
        putNullable("lat", target.lat?.takeIf { it.isFinite() })
        putNullable("lon", target.lon?.takeIf { it.isFinite() })
        put("precision", target.precision.name)
    }

    private fun decodeTarget(obj: JSONObject): NavigationStateStore.RouteTarget = NavigationStateStore.RouteTarget(
        label = obj.getString("label"),
        routingText = obj.getString("routingText"),
        lat = obj.nullableDouble("lat"),
        lon = obj.nullableDouble("lon"),
        precision = AddressPrecision.entries.firstOrNull { it.name == obj.optString("precision") }
            ?: AddressPrecision.UNKNOWN,
    )

    private fun JSONObject.putNullable(key: String, value: Any?) {
        put(key, value ?: JSONObject.NULL)
    }

    private fun JSONObject.nullableDouble(key: String): Double? = if (isNull(key)) null else getDouble(key)

    private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else getLong(key)

    private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

    private fun JSONArray?.toStringList(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { getString(it) }

    private fun JSONArray?.toTargetList(): List<NavigationStateStore.RouteTarget> =
        if (this == null) emptyList() else (0 until length()).map { decodeTarget(getJSONObject(it)) }
}
