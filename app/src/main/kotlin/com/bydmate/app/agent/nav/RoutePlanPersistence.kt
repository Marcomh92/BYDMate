package com.bydmate.app.agent.nav

import android.content.Context
import com.bydmate.app.agent.place.AddressPrecision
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
private object RoutePlanCodec {

    fun encode(route: NavigationStateStore.Route): JSONObject = JSONObject().apply {
        put("providerId", route.providerId)
        put("destination", route.destination)
        put("waypoints", JSONArray(route.waypoints))
        put("startedAtMs", route.startedAtMs)
        putNullable("destinationLat", route.destinationLat?.takeIf { it.isFinite() })
        putNullable("destinationLon", route.destinationLon?.takeIf { it.isFinite() })
        putNullable("routingQuery", route.routingQuery)
        putNullable("currentTarget", route.currentTarget?.let(::encodeTarget))
        put("remainingStops", JSONArray().apply { route.remainingStops.forEach { put(encodeTarget(it)) } })
        put("strategy", route.strategy.wire)
        putNullable("previewDeadlineMs", route.previewDeadlineMs)
        putNullable("restoredAtMs", route.restoredAtMs)
        putNullable("sourceRef", route.sourceRef)
    }

    fun decode(root: JSONObject): NavigationStateStore.Route = NavigationStateStore.Route(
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
    )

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
