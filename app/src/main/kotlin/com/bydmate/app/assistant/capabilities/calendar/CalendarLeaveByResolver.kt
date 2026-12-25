package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.ports.homeWorkSlotLabel
import com.bydmate.app.assistant.ports.LinkCalendarCache
import com.bydmate.app.assistant.ports.LinkContentHolder
import com.bydmate.app.voice.OnlineMeetingWords
import java.util.Locale
import kotlinx.coroutines.CancellationException

/** What the leave-by resolution knows about an event's place (Section 4.4.4). */
sealed interface EventPlace {
    /** Coordinates resolved for the event's location; [label] is the location text as written. */
    data class Resolved(val lat: Double, val lon: Double, val label: String) : EventPlace

    /** An online meeting (a URL or a known meeting marker): it has no travel time. */
    data object Online : EventPlace

    /** A location text that could not be matched confidently to a point. */
    data object Unresolved : EventPlace

    /** No location at all; the event is neither located nor online. */
    data object NoLocation : EventPlace
}

/** The leave-by computation for one located event (Section 4.4.4). */
sealed interface LeaveOutcome {
    /**
     * [leaveByMs] is `start − travel − buffer`; [trafficNow] is true when the estimate reflects
     * traffic at the current time instead of the requested departure time.
     */
    data class Computed(val leaveByMs: Long, val travelMin: Int, val trafficNow: Boolean) : LeaveOutcome

    /** No Google Maps API key is set, so no travel time can be measured. */
    data object NoMapsKey : LeaveOutcome

    /** The travel service gave no usable estimate (no route, no location fix, backend failure). */
    data object Unavailable : LeaveOutcome

    /**
     * The travel service refused the request with a final HTTP 4xx client error: repeating the
     * same request until the event, its place or its inputs change cannot succeed (CAL-14).
     */
    data object ClientError : LeaveOutcome
}

/**
 * A resolved place, whether the resolution called the geocoder, and whether a geocode lookup was
 * deferred: false when it came from a saved place, Home/Work/memory label or the location cache;
 * [deferred] is true when the caller's geocode budget was used up, so the place was not looked up.
 */
data class PlaceResolution(
    val place: EventPlace,
    val geocoded: Boolean,
    val deferred: Boolean = false,
)

/**
 * Resolves an event's place and computes its leave-by time (Section 4.4.4):
 *
 * 1. a saved place, Home, Work or a memory place label equal to the location text;
 * 2. a single clear geocode match for the full text (D-12, O-2): one candidate at house
 *    precision with a house number, or one named venue whose text covers the query;
 * 3. otherwise unresolved, with no leave-by.
 *
 * Geocode answers are cached in memory per location text for [PLACE_CACHE_TTL_MS] (bounded by
 * [PLACE_CACHE_MAX_ENTRIES]), so repeated agenda reads and snapshot refreshes do not call the
 * geocoder again for the same place while its event is cached. A lookup that found nothing is
 * kept only for [UNRESOLVED_CACHE_TTL_MS], because no data gives the same answer. The cache holds phone content
 * (location text) and is cleared per AV-16 as a [LinkContentHolder].
 *
 * The travel estimate comes from [TravelTimePort]; for an event more than
 * [DEPARTURE_LEAD_MS] ahead it asks for a traffic-aware estimate at the departure time (the
 * start minus the buffer), and the result says whether the estimate was for the current traffic.
 */
@Suppress("TooManyFunctions") // place resolution, cache upkeep and travel-time helpers share the resolver state
class CalendarLeaveByResolver(
    private val settings: AssistantSettings,
    private val savedPlaces: SavedPlacesPort,
    private val memory: MemoryPort,
    private val travelTime: TravelTimePort,
    private val resolveAddress: suspend (String) -> AddressCandidate?,
    private val wallClock: () -> Long = System::currentTimeMillis,
) : LinkContentHolder {

    private val cacheLock = Any()

    /** Location text to geocode answer, oldest first; cleared on AV-16 and pruned past its TTL. */
    private val placeCache = LinkedHashMap<String, CachedPlace>()

    /** Counts cache clears, so a lookup that was in flight during one is not cached. */
    private var clearCount = 0L

    /**
     * Resolves [location] in the Section 4.4.4 order; the phone's [online] flag applies only
     * when [location] names no street address or venue (D-11). Geocoding is allowed.
     */
    suspend fun resolvePlace(location: String?, online: Boolean): EventPlace =
        resolvePlace(location, online, allowGeocode = true).place

    /**
     * Resolves [location] in the Section 4.4.4 order and reports whether the geocoder was
     * called. A street address or venue in [location] beats the phone's [online] flag (D-11).
     * With [allowGeocode] false only the in-memory sources answer (online markers, saved
     * places, Home/Work/memory labels and the geocode cache); anything else is unresolved and
     * marked [PlaceResolution.deferred], because it was not looked up.
     */
    suspend fun resolvePlace(location: String?, online: Boolean, allowGeocode: Boolean): PlaceResolution {
        val text = location?.trim().orEmpty()
        if (isOnline(text, online)) return PlaceResolution(EventPlace.Online, geocoded = false)
        if (text.isEmpty()) return PlaceResolution(EventPlace.NoLocation, geocoded = false)
        savedPlaceFor(text)?.let { return PlaceResolution(it, geocoded = false) }
        memoryPlaceFor(text)?.let { return PlaceResolution(it, geocoded = false) }
        cachedPlace(text)?.let { return PlaceResolution(it, geocoded = false) }
        if (!allowGeocode) return PlaceResolution(EventPlace.Unresolved, geocoded = false, deferred = true)
        val clearsBefore = synchronized(cacheLock) { clearCount }
        val candidate = resolveAddress(text)
        val lat = candidate?.lat
        val lon = candidate?.lon
        val place = if (lat != null && lon != null) {
            EventPlace.Resolved(lat, lon, text)
        } else {
            EventPlace.Unresolved
        }
        cachePlace(text, place, clearsBefore)
        return PlaceResolution(place, geocoded = true)
    }

    override fun clearLinkContent() {
        synchronized(cacheLock) {
            clearCount += 1
            placeCache.clear()
        }
    }

    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        synchronized(cacheLock) {
            placeCache.entries.removeAll { nowWallMs - it.value.atMs > maxAgeMs }
        }
    }

    private fun cachedPlace(text: String): EventPlace? = synchronized(cacheLock) {
        val key = cacheKey(text)
        val entry = placeCache[key] ?: return null
        val ttlMs = if (entry.place == EventPlace.Unresolved) UNRESOLVED_CACHE_TTL_MS else PLACE_CACHE_TTL_MS
        if (wallClock() - entry.atMs > ttlMs) {
            placeCache.remove(key)
            return null
        }
        entry.place
    }

    private fun cachePlace(text: String, place: EventPlace, clearsBefore: Long) {
        synchronized(cacheLock) {
            if (clearCount != clearsBefore) return
            val nowMs = wallClock()
            placeCache.entries.removeAll { nowMs - it.value.atMs > PLACE_CACHE_TTL_MS }
            val key = cacheKey(text)
            if (!placeCache.containsKey(key)) {
                while (placeCache.size >= PLACE_CACHE_MAX_ENTRIES) {
                    val oldest = placeCache.keys.firstOrNull() ?: break
                    placeCache.remove(oldest)
                }
            }
            placeCache[key] = CachedPlace(place, nowMs)
        }
    }

    private fun cacheKey(text: String): String = text.trim().lowercase(Locale.ROOT)

    /**
     * Computes the leave-by time of an event starting at [startMs] for a resolved [place].
     * [nowMs] is the phone's clock, used to decide whether a departure estimate is asked for.
     * A missing or non-positive duration is [LeaveOutcome.Unavailable], or
     * [LeaveOutcome.ClientError] when the travel service reported a final HTTP 4xx answer.
     */
    suspend fun leaveBy(startMs: Long, place: EventPlace.Resolved, nowMs: Long): LeaveOutcome {
        if (!hasMapsKey()) return LeaveOutcome.NoMapsKey
        val bufferMs = settings.calendarLeaveBufferMin().coerceAtLeast(0) * 60_000L
        val departureMs = (startMs - bufferMs).takeIf { startMs - nowMs > DEPARTURE_LEAD_MS }
        val request = TravelTimeRequest(
            destination = RouteDestination.Coordinates(place.lat, place.lon, place.label),
            departureEpochMs = departureMs,
        )
        val estimate = when (val outcome = travelTime.estimate(request)) {
            is TravelTimeOutcome.Estimate -> outcome.estimate
            is TravelTimeOutcome.Failure -> return LeaveOutcome.Unavailable
        }
        val minutes = estimate.minutes?.takeIf { it > 0 }
            ?: return if (estimate.clientError) LeaveOutcome.ClientError else LeaveOutcome.Unavailable
        return LeaveOutcome.Computed(
            leaveByMs = startMs - minutes * 60_000L - bufferMs,
            travelMin = minutes,
            trafficNow = estimate.trafficNow,
        )
    }

    private suspend fun savedPlaceFor(text: String): EventPlace.Resolved? {
        val found = savedPlaces.findSavedPlace(text) as? SavedPlaceOutcome.Found ?: return null
        val place = found.place
        val matches = place.name.equals(text, ignoreCase = true) ||
            place.address?.trim()?.equals(text, ignoreCase = true) == true
        return if (matches) EventPlace.Resolved(place.lat, place.lon, text) else null
    }

    private suspend fun memoryPlaceFor(text: String): EventPlace.Resolved? {
        val slotLabel = homeWorkSlotLabel(text) ?: text
        val found = memory.placeSlot(slotLabel) as? PlaceSlotOutcome.Found ?: return null
        val lat = found.slot.lat
        val lon = found.slot.lon
        return if (lat != null && lon != null) EventPlace.Resolved(lat, lon, text) else null
    }

    private suspend fun hasMapsKey(): Boolean = try {
        settings.googleMapsApiKey().trim().isNotEmpty()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (ignored: Exception) {
        false
    }

    private data class CachedPlace(val place: EventPlace, val atMs: Long)

    companion object {
        /** Events further ahead than this get a departure-time estimate (Section 4.4.4). */
        const val DEPARTURE_LEAD_MS: Long = 30 * 60_000L

        /** How long a geocode answer is reused for the same location text (the event cache horizon). */
        const val PLACE_CACHE_TTL_MS: Long = LinkCalendarCache.HORIZON_MS

        /** How long a lookup that found nothing is reused before the geocoder is asked again. */
        const val UNRESOLVED_CACHE_TTL_MS: Long = 5 * 60_000L

        /** Most location texts kept in the geocode cache; the oldest is dropped first. */
        const val PLACE_CACHE_MAX_ENTRIES: Int = 32

        private val URL_PATTERN = Regex("""(https?://|www\.)\S+""")

        private val NON_WORD_PATTERN = Regex("""[^\p{L}\p{N}]+""")

        /** [OnlineMeetingWords.MARKERS] as whole words only, so a place name containing one is left intact. */
        private val ONLINE_MARKER_PATTERN: Regex = run {
            // Longest first, so "teams meeting" wins over "teams".
            val alternatives = OnlineMeetingWords.MARKERS.sortedByDescending { it.length }
                .joinToString("|") { Regex.escape(it) }
            Regex("""(?<![\p{L}\p{N}])(?:$alternatives)(?![\p{L}\p{N}])""")
        }

        /**
         * True when an event is online (D-11): its [location] is empty (then the phone's
         * [phoneOnline] flag decides) or the location is itself only a meeting link or marker.
         * A street address or venue beats a meeting link that came from the description.
         */
        fun isOnline(location: String?, phoneOnline: Boolean): Boolean {
            val text = location?.trim().orEmpty()
            if (text.isEmpty()) return phoneOnline
            return isOnlineText(text)
        }

        /**
         * True when [text] is just an online meeting: nothing but a URL, known meeting markers
         * (including join-link lead-ins such as "Join with Google Meet") and separators remains
         * once those are removed (D-11). A location that also names a street address or venue
         * is not online.
         */
        fun isOnlineText(text: String?): Boolean {
            val trimmed = text?.trim().orEmpty()
            if (trimmed.isEmpty()) return false
            val withoutUrls = URL_PATTERN.replace(trimmed.lowercase(Locale.ROOT), " ")
            val rest = ONLINE_MARKER_PATTERN.replace(withoutUrls, " ")
            return NON_WORD_PATTERN.replace(rest, "").isEmpty()
        }
    }
}
