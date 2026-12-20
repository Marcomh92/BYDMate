package com.bydmate.app.agent.poi

import android.util.Log
import com.bydmate.app.data.charging.MAP_USER_AGENT
import com.bydmate.app.data.charging.MapBadAnswer
import com.bydmate.app.data.charging.awaitRead
import com.bydmate.app.data.charging.mapOutcome
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** One measured drive between two points: the direct leg and the via-candidate leg differ only by
 *  whether the candidate is passed as an intermediate. */
data class MeasuredLeg(val seconds: Int, val meters: Int, val encodedPolyline: String?)

/**
 * Routes API `computeRoutes` with live traffic — the measurement behind a traffic-aware detour.
 *
 * The detour is the difference between the direct leg and the same leg with the place as an
 * intermediate: `T(direct) − T(via)`. Anything else (a straight-line estimate, a "distance to the
 * route" guess) would be a number this app cannot defend, so the ranking has no other source.
 *
 * `TRAFFIC_AWARE` requires `travelMode: DRIVE` and takes the current time when `departureTime` is
 * omitted, which is what a "stop on the route" question asks. The field mask is the one the docs
 * publish for this use; the SKU is set by the traffic preference, not by the mask, so narrowing it
 * does not make the call cheaper.
 */
@Singleton
class GoogleRoutesDetourClient @Inject constructor(private val http: OkHttpClient) {

    /** Test seams. */
    internal var endpoint = "https://routes.googleapis.com/directions/v2:computeRoutes"
    internal var callTimeoutMs = 8_000L

    /**
     * The leg from [origin] to [destination], optionally through [via].
     *
     * A successful result carrying `null` means Routes answered with **no route** — a valid answer
     * (a point across water, a closed road), not a failure. A failure is the [Result]'s exception.
     */
    suspend fun measure(
        origin: RouteAnchor,
        destination: RouteAnchor,
        via: RouteAnchor?,
        apiKey: String,
    ): Result<MeasuredLeg?> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IOException("Maps Platform key required in settings"))
        try {
            val routesHttp = http.newBuilder().callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS).build()
            val leg = routesHttp.newCall(requestOf(origin, destination, via, apiKey))
                .awaitRead { resp -> parse(resp.body?.string().orEmpty()) }
            Result.success(leg)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "routes: ${mapOutcome(e)}")
            Result.failure(e)
        }
    }

    private fun requestOf(
        origin: RouteAnchor,
        destination: RouteAnchor,
        via: RouteAnchor?,
        apiKey: String,
    ): Request {
        val body = JSONObject()
            .put("origin", waypointOf(origin))
            .put("destination", waypointOf(destination))
            .put("travelMode", "DRIVE")
            .put("routingPreference", "TRAFFIC_AWARE")
        // "via" makes the point a pass-through on the way: without it Routes prices a stopover.
        if (via != null) body.put("intermediates", JSONArray().put(waypointOf(via).put("via", true)))
        return Request.Builder()
            .url(endpoint)
            .header("User-Agent", MAP_USER_AGENT)
            .header("X-Goog-Api-Key", apiKey)
            .header("X-Goog-FieldMask", FIELD_MASK)
            .post(body.toString().toRequestBody(JSON))
            .build()
    }

    private fun waypointOf(anchor: RouteAnchor): JSONObject = JSONObject().put(
        "location",
        JSONObject().put(
            "latLng",
            JSONObject().put("latitude", anchor.lat).put("longitude", anchor.lon),
        ),
    )

    /** An empty `routes` array is a valid "no route"; a route without a parseable duration is not. */
    private fun parse(body: String): MeasuredLeg? {
        // An empty repeated field is omitted from the JSON, so a missing `routes` key is the
        // genuine no-route answer; only a PRESENT array is parsed strictly.
        val routes = JSONObject(body).optJSONArray("routes") ?: return null
        if (routes.length() == 0) return null
        val route = routes.optJSONObject(0)
        val seconds = route?.let { parseDurationSeconds(it.optString("duration")) }
        val meters = route?.optInt("distanceMeters", -1) ?: -1
        if (route == null || seconds == null || meters < 0) throw MapBadAnswer("bad route")
        return MeasuredLeg(
            seconds = seconds,
            meters = meters,
            encodedPolyline = route.optJSONObject("polyline")?.optString("encodedPolyline")
                ?.takeIf { it.isNotBlank() },
        )
    }

    /** Protobuf Duration: seconds with an optional fraction and a trailing `s` (`"1234s"`, `"3.5s"`). */
    private fun parseDurationSeconds(text: String): Int? =
        text.trim().removeSuffix("s").toDoubleOrNull()?.roundToInt()?.takeIf { it >= 0 }

    private companion object {
        const val TAG = "GoogleRoutesDetour"
        const val FIELD_MASK = "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
