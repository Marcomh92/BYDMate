package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.util.Log
import com.bydmate.app.agent.place.GooglePlaceDetailsClient
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.RouteDestination
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The geocode chain of free-text address resolution (Section 4.13): Google Places text search
 * when a Maps key exists, then the Android [Geocoder], then nothing.
 *
 * [resolve] never fails: a missing or failing backend degrades to the next step, and when every
 * step finds nothing the outcome is [AddressResolveOutcome.Unresolved], so the caller passes the
 * driver's text to the navigator as given. One match becomes a resolved destination (coordinates
 * when the backend returned them, the formatted address otherwise); several become candidates for
 * the caller's `multiple` answer.
 *
 * [lookup] is the [AddressLookupSource] seam of [SavedPlacesService] (P3-U1): the same chain
 * expressed as candidates, empty when nothing matched.
 */
@Singleton
@Suppress("TooManyFunctions") // one small function per chain step and per backend's candidate conversion
class GeocodeChain @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AssistantSettings,
    private val googlePlaces: GooglePlaceDetailsClient,
    private val location: LocationPort,
) : AddressLookupSource {

    /** Resolves [query] through Google Places, then the Android Geocoder. Blank text is unresolved. */
    suspend fun resolve(query: String): AddressResolveOutcome {
        val text = query.trim()
        if (text.isEmpty()) return AddressResolveOutcome.Unresolved
        searchGoogle(text)?.let { return it }
        val geocoded = geocodeAndroid(text)
        if (geocoded.isNotEmpty()) return outcomeOf(geocoded, BACKEND_GEOCODER)
        return AddressResolveOutcome.Unresolved
    }

    /** The [AddressLookupSource] view of [resolve]: candidates for [query], empty when nothing matched. */
    override suspend fun lookup(query: String): AddressLookupOutcome = when (val outcome = resolve(query)) {
        is AddressResolveOutcome.Resolved -> AddressLookupOutcome.Candidates(
            candidates = listOf(outcome.destination.asCandidate()),
            backend = outcome.backend,
        )
        is AddressResolveOutcome.Candidates -> AddressLookupOutcome.Candidates(outcome.candidates, outcome.backend)
        AddressResolveOutcome.Unresolved -> AddressLookupOutcome.Candidates(emptyList(), "")
        is AddressResolveOutcome.Failure -> AddressLookupOutcome.Failure(outcome.reason)
    }

    /** Step one: Google Places text search when a Maps key is configured; null when it yields no match. */
    @Suppress("TooGenericExceptionCaught") // a failing search degrades to the next chain step
    private suspend fun searchGoogle(text: String): AddressResolveOutcome? {
        val apiKey = mapsApiKey()
        if (apiKey.isEmpty()) return null
        val places = try {
            googlePlaces.search(
                query = text,
                city = null,
                location = currentAnchor(),
                apiKey = apiKey,
                language = settings.voiceLanguage().code,
            ).getOrNull()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "Google Places geocode failed: ${error.javaClass.simpleName}")
            null
        }
        val candidates = places.orEmpty()
            .mapNotNull { it.toCandidate() }
            .distinctBy { it.formatted.lowercase(Locale.ROOT) }
            .take(MAX_CANDIDATES)
        if (candidates.isEmpty()) return null
        return outcomeOf(candidates, BACKEND_GOOGLE)
    }

    /** Step two: the Android platform Geocoder on the IO dispatcher; empty when it is absent or fails. */
    private suspend fun geocodeAndroid(text: String): List<AddressCandidate> {
        if (!Geocoder.isPresent()) return emptyList()
        return withContext(Dispatchers.IO) { findPlatformAddresses(text) }
    }

    @Suppress("DEPRECATION", "TooGenericExceptionCaught") // platform Geocoder is synchronous; any failure is no match
    private fun findPlatformAddresses(text: String): List<AddressCandidate> = try {
        val geocoder = Geocoder(context, Locale.getDefault())
        geocoder.getFromLocationName(text, MAX_CANDIDATES).orEmpty()
            .mapNotNull { it.toCandidate() }
            .distinctBy { it.formatted.lowercase(Locale.ROOT) }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "Android geocoder failed: ${error.javaClass.simpleName}")
        emptyList()
    }

    private fun outcomeOf(candidates: List<AddressCandidate>, backend: String): AddressResolveOutcome {
        val single = candidates.singleOrNull() ?: return AddressResolveOutcome.Candidates(candidates, backend)
        val lat = single.lat
        val lon = single.lon
        val destination = if (lat != null && lon != null) {
            RouteDestination.Coordinates(lat = lat, lon = lon, label = single.formatted)
        } else {
            RouteDestination.Text(query = single.formatted, label = single.formatted)
        }
        return AddressResolveOutcome.Resolved(destination, backend)
    }

    @Suppress("TooGenericExceptionCaught") // an unreadable key degrades to the next chain step
    private suspend fun mapsApiKey(): String = try {
        settings.googleMapsApiKey().trim()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "maps key read failed: ${error.javaClass.simpleName}")
        ""
    }

    /** Location bias for the Places text search; null when no fix is known, which is not an error. */
    @Suppress("TooGenericExceptionCaught") // no location is a valid state: search without location bias
    private suspend fun currentAnchor(): RouteAnchor? = try {
        when (val outcome = location.currentFix()) {
            is LocationOutcome.Fix -> RouteAnchor(outcome.fix.lat, outcome.fix.lon)
            is LocationOutcome.Failure -> null
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "location read failed: ${error.javaClass.simpleName}")
        null
    }

    private fun PlaceDetails.toCandidate(): AddressCandidate? {
        val formatted = formattedPlace(name, address) ?: return null
        return if (validCoordinates(lat, lon)) {
            AddressCandidate(formatted, lat, lon)
        } else {
            AddressCandidate(formatted)
        }
    }

    private fun Address.toCandidate(): AddressCandidate? {
        val lines = (0..maxAddressLineIndex)
            .mapNotNull { index -> getAddressLine(index)?.trim()?.takeIf { it.isNotEmpty() } }
        val formatted = lines.joinToString(", ")
        if (formatted.isEmpty()) return null
        return if (validCoordinates(latitude, longitude)) {
            AddressCandidate(formatted, latitude, longitude)
        } else {
            AddressCandidate(formatted)
        }
    }

    private fun validCoordinates(lat: Double, lon: Double): Boolean {
        if (!lat.isFinite() || !lon.isFinite()) return false
        return lat in -90.0..90.0 && lon in -180.0..180.0
    }

    /**
     * One-line address of a Places result: the address alone when it already names the place,
     * otherwise place name and address together; null when both are blank.
     */
    private fun formattedPlace(name: String, address: String?): String? {
        val placeName = name.trim()
        val street = address?.trim().orEmpty()
        return when {
            street.isEmpty() -> placeName.ifEmpty { null }
            placeName.isEmpty() -> street
            street.contains(placeName, ignoreCase = true) -> street
            else -> "$placeName, $street"
        }
    }

    private fun RouteDestination.asCandidate(): AddressCandidate = when (this) {
        is RouteDestination.Coordinates -> AddressCandidate(label, lat, lon)
        is RouteDestination.Text -> AddressCandidate(label)
    }

    companion object {
        /** Backend name of a match from Google Places text search. */
        const val BACKEND_GOOGLE: String = "google_places"

        /** Backend name of a match from the Android platform Geocoder. */
        const val BACKEND_GEOCODER: String = "android_geocoder"

        /** At most this many candidates are returned per lookup. */
        const val MAX_CANDIDATES: Int = 5

        private const val TAG = "GeocodeChain"
    }
}
