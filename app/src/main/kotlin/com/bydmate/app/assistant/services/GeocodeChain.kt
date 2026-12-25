package com.bydmate.app.assistant.services

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.bydmate.app.agent.place.AddressPrecision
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
import com.bydmate.app.assistant.ports.hasHouseNumber
import com.bydmate.app.data.automation.PlaceGeometry
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The geocode chain of free-text address resolution (Section 4.13): Google Places text search
 * when a Maps key exists, then the Android [Geocoder], then nothing. Both backends answer in the
 * configured voice language (`AssistantSettings.voiceLanguage`).
 *
 * [resolve] never fails: a missing or failing backend degrades to the next step, and when every
 * step finds nothing the outcome is [AddressResolveOutcome.Unresolved], so the caller passes the
 * driver's text to the navigator as given. One match becomes a resolved destination (coordinates
 * when the backend returned them, the formatted address otherwise) carrying the match's
 * [AddressPrecision]; it is flagged `approximate` unless the query had a house number and the
 * match precision is [AddressPrecision.HOUSE] (D3.2). Several become candidates for the
 * caller's `multiple` answer; every resolution logs the backend and precision (D3.6).
 * Text without a house number that Google Places matches once is also checked against the
 * Android [Geocoder] for hits that share a meaningful word with the driver's text, so several
 * matching streets or localities become candidates instead of arbitrarily keeping the first
 * match; identical formatted text from both backends is one place regardless of their distance.
 *
 * [lookup] is the [AddressLookupSource] seam of [SavedPlacesService] (P3-U1): the same chain
 * expressed as candidates, empty when nothing matched. [anchor] resolves one point for callers
 * that re-anchor a stored route whose destination is text, so those never fall back to the
 * city-level weather geocoder.
 */
@Singleton
@Suppress("TooManyFunctions") // one small function per chain step and per backend's candidate conversion
class GeocodeChain @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AssistantSettings,
    private val googlePlaces: GooglePlaceDetailsClient,
    private val location: LocationPort,
) : AddressLookupSource {

    /**
     * Runs the blocking platform lookup below API 33 apart from its caller, so a caller's timeout
     * or cancellation returns at once; an abandoned lookup ends when the platform returns.
     */
    private val blockingLookups = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Resolves [query] through Google Places, then the Android Geocoder. Blank text is unresolved. */
    suspend fun resolve(query: String): AddressResolveOutcome {
        val text = query.trim()
        if (text.isEmpty()) return AddressResolveOutcome.Unresolved
        val google = searchGoogle(text)
        if (google != null) return resolveGoogle(text, google)
        val geocoded = geocodeAndroid(text)
        if (geocoded.isNotEmpty()) return outcomeOf(geocoded, BACKEND_GEOCODER, text)
        return AddressResolveOutcome.Unresolved
    }

    /**
     * Google's result: several hits are already candidates; one hit for text with a house number
     * is resolved directly (the match precision decides whether it is exact, D3.2); one hit for
     * text without a house number is checked against the platform Geocoder so another street or
     * locality with the same name surfaces as several candidates. Geocoder hits that do not
     * share a word with the query are dropped, because the platform geocoder matches fuzzy
     * prefixes that the driver did not say.
     */
    private suspend fun resolveGoogle(
        text: String,
        google: List<AddressCandidate>,
    ): AddressResolveOutcome {
        if (google.size > 1) return AddressResolveOutcome.Candidates(google, BACKEND_GOOGLE)
        if (hasHouseNumber(text)) return outcomeOf(google, BACKEND_GOOGLE, text)
        val geocoded = geocodeAndroid(text).filter { matchesQuery(it, text) }
        if (geocoded.isEmpty()) return outcomeOf(google, BACKEND_GOOGLE, text)
        val merged = distinctCandidates(google + geocoded)
        val backend = if (merged.size > google.size) BACKEND_GOOGLE_GEOCODER else BACKEND_GOOGLE
        return outcomeOf(merged, backend, text)
    }

    /**
     * A point for [query] only when the chain has one clear match for its full text
     * (Section 4.4.4, D-12, O-2): a single result for a house-number query at house precision
     * whose place text covers the query, or a single named venue whose name and address cover
     * the query's words (so a result in another town is rejected). Several candidates, a looser
     * street or area match and a failure all return null; unlike [anchor] it never picks one of
     * several candidates.
     */
    suspend fun resolveConfident(query: String): AddressCandidate? {
        val text = query.trim()
        if (text.isEmpty()) return null
        val google = searchGoogleMatches(text)
        if (google != null) return confidentGoogleCandidate(text, google)
        val single = geocodeAndroid(text).singleOrNull() ?: return null
        if (single.lat == null || single.lon == null) return null
        if (!hasHouseNumber(text) || single.precision != AddressPrecision.HOUSE) return null
        if (!coversQuery(text, single.formatted)) return null
        return single
    }

    /** The single Google match for [text] when it is clear enough to be the one point; null otherwise. */
    private fun confidentGoogleCandidate(text: String, google: List<PlaceMatch>): AddressCandidate? {
        if (google.size > 1) return null
        val match = google.single()
        val candidate = match.candidate
        if (candidate.lat == null || candidate.lon == null) return null
        val houseMatch = hasHouseNumber(text) && candidate.precision == AddressPrecision.HOUSE &&
            coversQuery(text, candidate.formatted)
        if (houseMatch) return candidate
        return candidate.takeIf { isConfidentVenueMatch(text, match) }
    }

    /**
     * One point for [query], used to anchor route-relative searches and the arrival check of a
     * text destination: the coordinates of a resolved destination, or of the first candidate
     * that carries them, with the match's [AddressPrecision]. Null when the chain found nothing
     * or only text without coordinates; never throws (see [resolve]).
     */
    suspend fun anchor(query: String): RouteAnchor? = when (val outcome = resolve(query)) {
        is AddressResolveOutcome.Resolved ->
            (outcome.destination as? RouteDestination.Coordinates)?.let { destination ->
                RouteAnchor(destination.lat, destination.lon, outcome.precision)
            }
        is AddressResolveOutcome.Candidates -> outcome.candidates.firstNotNullOfOrNull(::candidateAnchor)
        AddressResolveOutcome.Unresolved, is AddressResolveOutcome.Failure -> null
    }

    private fun candidateAnchor(candidate: AddressCandidate): RouteAnchor? {
        val lat = candidate.lat ?: return null
        val lon = candidate.lon ?: return null
        if (!validCoordinates(lat, lon)) return null
        return RouteAnchor(lat, lon, candidate.precision)
    }

    /** The [AddressLookupSource] view of [resolve]: candidates for [query], empty when nothing matched. */
    override suspend fun lookup(query: String): AddressLookupOutcome = when (val outcome = resolve(query)) {
        is AddressResolveOutcome.Resolved -> AddressLookupOutcome.Candidates(
            candidates = listOf(outcome.destination.asCandidate(outcome.precision)),
            backend = outcome.backend,
        )
        is AddressResolveOutcome.Candidates -> AddressLookupOutcome.Candidates(outcome.candidates, outcome.backend)
        AddressResolveOutcome.Unresolved -> AddressLookupOutcome.Candidates(emptyList(), "")
        is AddressResolveOutcome.Failure -> AddressLookupOutcome.Failure(outcome.reason)
    }

    /** Step one: Google Places text search when a Maps key is configured; null when it yields no match. */
    private suspend fun searchGoogle(text: String): List<AddressCandidate>? =
        searchGoogleMatches(text)?.map { it.candidate }

    /**
     * Google Places text-search hits with their original [PlaceDetails] (kept for the venue
     * name, address and types the confident-place rule checks), or null when the search yields
     * nothing or no Maps key is configured.
     */
    @Suppress("TooGenericExceptionCaught") // a failing search degrades to the next chain step
    private suspend fun searchGoogleMatches(text: String): List<PlaceMatch>? {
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
        val matches = places.orEmpty()
            .mapNotNull { it.toMatch() }
            .distinctBy { it.candidate.formatted.lowercase(Locale.ROOT) }
            .take(MAX_CANDIDATES)
        return matches.takeIf { it.isNotEmpty() }
    }

    private data class PlaceMatch(val details: PlaceDetails, val candidate: AddressCandidate)

    private fun PlaceDetails.toMatch(): PlaceMatch? {
        val candidate = toCandidate() ?: return null
        return PlaceMatch(this, candidate)
    }

    /**
     * True when a single Google Places result is a named venue for [query] (D-12, O-2): the
     * result is not a plain address or area (precision [AddressPrecision.UNKNOWN]), carries a
     * name and an address, and every word of the full [query] appears in that name and address,
     * so a query naming another town is rejected. Ambiguity is excluded by the caller requiring
     * exactly one result.
     */
    private fun isConfidentVenueMatch(query: String, match: PlaceMatch): Boolean {
        if (match.candidate.precision != AddressPrecision.UNKNOWN) return false
        val name = match.details.name.trim()
        val address = match.details.address?.trim().orEmpty()
        if (name.isEmpty() || address.isEmpty()) return false
        return coversQuery(query, "$name, $address")
    }

    /**
     * True when every word of [query] appears in [text] (checked lowercased, word by word). A
     * country written after the last comma of [query] is ignored, because the result may name it
     * in another language or not at all.
     */
    private fun coversQuery(query: String, text: String): Boolean {
        val wanted = wordTokens(TRAILING_COUNTRY.replace(query.lowercase(Locale.ROOT), ""))
        if (wanted.isEmpty()) return false
        val found = wordTokens(text)
        return wanted.all { it in found }
    }

    /** Lowercased letter and digit words of [text]; a Dutch postcode is one word, spaced or not. */
    private fun wordTokens(text: String): Set<String> {
        val joined = DUTCH_POSTCODE.replace(text.lowercase(Locale.ROOT), "$1$2")
        return TOKEN_SPLIT.split(joined).filterTo(mutableSetOf()) { it.isNotBlank() }
    }

    /**
     * Step two: the Android platform Geocoder; empty when it is absent, fails or times out.
     * API 33 and newer use the asynchronous listener overload, so cancellation and
     * [GEOCODER_TIMEOUT_MS] drop the request without blocking the caller. Below API 33 the
     * platform only has the synchronous call, which ignores interrupts: it runs detached on an IO
     * thread and only the wait for it is cancelled or timed out.
     */
    private suspend fun geocodeAndroid(text: String): List<AddressCandidate> {
        if (!Geocoder.isPresent()) return emptyList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return findPlatformAddressesAsync(text)
        }
        val lookup = blockingLookups.async { findPlatformAddresses(text) }
        return withTimeoutOrNull(GEOCODER_TIMEOUT_MS) { lookup.await() } ?: run {
            Log.w(TAG, "Android geocoder timed out after ${GEOCODER_TIMEOUT_MS}ms")
            emptyList()
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @Suppress("DEPRECATION", "TooGenericExceptionCaught") // platform Geocoder listener API; any failure is no match
    private suspend fun findPlatformAddressesAsync(text: String): List<AddressCandidate> {
        val geocoder = Geocoder(context, geocoderLocale())
        val addresses = withTimeoutOrNull(GEOCODER_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine<List<Address>> { continuation ->
                    try {
                        geocoder.getFromLocationName(
                            text,
                            MAX_CANDIDATES,
                            object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    if (continuation.isActive) continuation.resume(addresses)
                                }

                                override fun onError(errorMessage: String?) {
                                    Log.w(TAG, "Android geocoder failed: ${errorMessage ?: "unknown error"}")
                                    if (continuation.isActive) continuation.resume(emptyList())
                                }
                            },
                        )
                    } catch (cancel: CancellationException) {
                        continuation.resumeWithException(cancel)
                    } catch (error: Exception) {
                        Log.w(TAG, "Android geocoder failed: ${error.javaClass.simpleName}")
                        if (continuation.isActive) continuation.resume(emptyList())
                    }
                }
            }
        } ?: run {
            Log.w(TAG, "Android geocoder timed out after ${GEOCODER_TIMEOUT_MS}ms")
            emptyList()
        }
        return addresses
            .mapNotNull { it.toCandidate() }
            .distinctBy { it.formatted.lowercase(Locale.ROOT) }
    }

    @Suppress("DEPRECATION", "TooGenericExceptionCaught") // platform Geocoder is synchronous; any failure is no match
    private fun findPlatformAddresses(text: String): List<AddressCandidate> = try {
        val geocoder = Geocoder(context, geocoderLocale())
        geocoder.getFromLocationName(text, MAX_CANDIDATES).orEmpty()
            .mapNotNull { it.toCandidate() }
            .distinctBy { it.formatted.lowercase(Locale.ROOT) }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "Android geocoder failed: ${error.javaClass.simpleName}")
        emptyList()
    }

    /**
     * The locale the platform Geocoder answers in: the configured voice language, so results
     * match the language the driver speaks, or the system default when that language tag names no
     * locale.
     */
    private fun geocoderLocale(): Locale {
        val locale = Locale.forLanguageTag(settings.voiceLanguage().code)
        return if (locale.language.isEmpty()) Locale.getDefault() else locale
    }

    private fun outcomeOf(
        candidates: List<AddressCandidate>,
        backend: String,
        query: String,
    ): AddressResolveOutcome {
        val single = candidates.singleOrNull() ?: return AddressResolveOutcome.Candidates(candidates, backend)
        val lat = single.lat
        val lon = single.lon
        val destination = if (lat != null && lon != null) {
            RouteDestination.Coordinates(lat = lat, lon = lon, label = single.formatted)
        } else {
            RouteDestination.Text(query = single.formatted, label = single.formatted)
        }
        val approximate = !isExactHouseMatch(query, single.precision)
        Log.i(TAG, "resolve backend=$backend precision=${single.precision} approximate=$approximate")
        return AddressResolveOutcome.Resolved(
            destination = destination,
            backend = backend,
            approximate = approximate,
            precision = single.precision,
        )
    }

    /**
     * True when [query] is a house-number address and the match [precision] is
     * [AddressPrecision.HOUSE], the only case where a match is exact (D3.2).
     */
    private fun isExactHouseMatch(query: String, precision: AddressPrecision): Boolean =
        hasHouseNumber(query) && precision == AddressPrecision.HOUSE

    /**
     * True when [candidate] shares a meaningful word with [query]; platform Geocoder prefix
     * matches that share nothing with what the driver said are not real candidates. Generic
     * articles, street types and country words do not count as a shared word.
     */
    private fun matchesQuery(candidate: AddressCandidate, query: String): Boolean {
        val queryTokens = significantTokens(query)
        if (queryTokens.isEmpty()) return true
        return significantTokens(candidate.formatted).any { it in queryTokens }
    }

    /** Candidates in order without duplicates, capped at [MAX_CANDIDATES]. */
    private fun distinctCandidates(candidates: List<AddressCandidate>): List<AddressCandidate> {
        val result = mutableListOf<AddressCandidate>()
        for (candidate in candidates) {
            if (result.none { sameCandidate(it, candidate) }) result += candidate
            if (result.size >= MAX_CANDIDATES) break
        }
        return result
    }

    /**
     * Two candidates name the same place when their normalized text matches (providers pick
     * different representative points for the same long street or locality, so distance is
     * ignored); differently worded hits must be within [SAME_MATCH_RADIUS_METERS] and have the
     * same primary name tokens, with no conflicting non-generic words. A shared locality or
     * generic street word alone is not identity evidence.
     */
    private fun sameCandidate(first: AddressCandidate, second: AddressCandidate): Boolean {
        val left = normalizedText(first.formatted)
        val right = normalizedText(second.formatted)
        if (left == right) return true
        val distanceMeters = candidateDistanceMeters(first, second) ?: return false
        if (distanceMeters > SAME_MATCH_RADIUS_METERS) return false
        val leftPrimary = primaryNameTokens(left)
        if (leftPrimary.isEmpty() || leftPrimary != primaryNameTokens(right)) return false
        val leftWords = significantTokens(left)
        val rightWords = significantTokens(right)
        return leftWords.containsAll(rightWords) || rightWords.containsAll(leftWords)
    }

    /** Distance between the candidate points in metres, or null when either lacks coordinates. */
    private fun candidateDistanceMeters(first: AddressCandidate, second: AddressCandidate): Double? {
        val firstLat = first.lat ?: return null
        val firstLon = first.lon ?: return null
        val secondLat = second.lat ?: return null
        val secondLon = second.lon ?: return null
        return PlaceGeometry.distanceMeters(firstLat, firstLon, secondLat, secondLon)
    }

    /** Lowercased text with surrounding whitespace trimmed and internal whitespace collapsed. */
    private fun normalizedText(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(WHITESPACE, " ")

    /** Significant words of the primary (first comma-separated) name in [text]. */
    private fun primaryNameTokens(text: String): Set<String> = significantTokens(text.substringBefore(','))

    /**
     * Meaningful words of [text]: at least [MIN_NAME_TOKEN_LENGTH] characters, no digits (house
     * numbers, postcodes), and none of [GENERIC_NAME_TOKENS].
     */
    private fun significantTokens(text: String): Set<String> =
        tokensOf(text).filterTo(mutableSetOf()) { token ->
            token.length >= MIN_NAME_TOKEN_LENGTH && token.none { it.isDigit() } && token !in GENERIC_NAME_TOKENS
        }

    /** Lowercased words of [text] of at least [MIN_TOKEN_LENGTH] characters. */
    private fun tokensOf(text: String): Set<String> =
        text.lowercase(Locale.ROOT).split(TOKEN_SPLIT).filterTo(mutableSetOf()) { it.length >= MIN_TOKEN_LENGTH }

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
        val precision = googlePrecision(types)
        return if (validCoordinates(lat, lon)) {
            AddressCandidate(formatted, lat, lon, precision)
        } else {
            AddressCandidate(formatted, precision = precision)
        }
    }

    /**
     * Address precision of a Google Places result from its `types` (D3.1): a house-level type
     * wins over a street, which wins over an area; anything else is unknown.
     */
    private fun googlePrecision(types: List<String>): AddressPrecision {
        val normalized = types.map { it.trim().lowercase(Locale.ROOT) }
        return when {
            normalized.any { it in GOOGLE_HOUSE_TYPES } -> AddressPrecision.HOUSE
            normalized.any { it in GOOGLE_STREET_TYPES } -> AddressPrecision.STREET
            normalized.any(::isGoogleAreaType) -> AddressPrecision.AREA
            else -> AddressPrecision.UNKNOWN
        }
    }

    private fun isGoogleAreaType(type: String): Boolean =
        type in GOOGLE_AREA_TYPES || type.startsWith(GOOGLE_SUBLOCALITY_PREFIX) ||
            type.startsWith(GOOGLE_ADMIN_AREA_PREFIX)

    /**
     * Address precision of a platform [Address] (D3.1): a sub-thoroughfare (house number) is
     * HOUSE, a thoroughfare alone is STREET, and anything else is AREA.
     */
    private fun Address.platformPrecision(): AddressPrecision = when {
        !subThoroughfare.isNullOrBlank() -> AddressPrecision.HOUSE
        !thoroughfare.isNullOrBlank() -> AddressPrecision.STREET
        else -> AddressPrecision.AREA
    }

    private fun Address.toCandidate(): AddressCandidate? {
        val lines = (0..maxAddressLineIndex)
            .mapNotNull { index -> getAddressLine(index)?.trim()?.takeIf { it.isNotEmpty() } }
        val formatted = lines.joinToString(", ")
        if (formatted.isEmpty()) return null
        val precision = platformPrecision()
        return if (validCoordinates(latitude, longitude)) {
            AddressCandidate(formatted, latitude, longitude, precision)
        } else {
            AddressCandidate(formatted, precision = precision)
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

    private fun RouteDestination.asCandidate(precision: AddressPrecision): AddressCandidate = when (this) {
        is RouteDestination.Coordinates -> AddressCandidate(label, lat, lon, precision)
        is RouteDestination.Text -> AddressCandidate(label, precision = precision)
    }

    companion object {
        /** Backend name of a match from Google Places text search. */
        const val BACKEND_GOOGLE: String = "google_places"

        /** Backend name of a match from the Android platform Geocoder. */
        const val BACKEND_GEOCODER: String = "android_geocoder"

        /** Backend name when both Google Places and the platform Geocoder supplied candidates. */
        const val BACKEND_GOOGLE_GEOCODER: String = "google_places+android_geocoder"

        /** At most this many candidates are returned per lookup. */
        const val MAX_CANDIDATES: Int = 5

        /** How long one platform Geocoder request may take before it is abandoned (no match). */
        private const val GEOCODER_TIMEOUT_MS: Long = 5_000L

        /** Differently worded hits this close, with the same primary name, are the same place. */
        private const val SAME_MATCH_RADIUS_METERS: Double = 200.0

        /** Google `places.types` that name a house-level location (D3.1). */
        private val GOOGLE_HOUSE_TYPES = setOf("street_address", "premise", "subpremise")

        /** Google `places.types` that name a street without a house number (D3.1). */
        private val GOOGLE_STREET_TYPES = setOf("route")

        /** Google `places.types` that name an area (D3.1); sublocality and admin-area prefixes add more. */
        private val GOOGLE_AREA_TYPES = setOf("locality", "postal_code")

        private const val GOOGLE_SUBLOCALITY_PREFIX = "sublocality"

        private const val GOOGLE_ADMIN_AREA_PREFIX = "administrative_area"

        /** Words shorter than this are too short to be meaningful address words. */
        private const val MIN_TOKEN_LENGTH = 2

        /** Address words of at least this length may prove two differently worded hits match. */
        private const val MIN_NAME_TOKEN_LENGTH = 3

        /**
         * Articles, street-type words and country names: they are never identity evidence for
         * differently worded hits. Locality tokens stay in the full word set so two same-named
         * streets in different cities do not merge.
         */
        private val GENERIC_NAME_TOKENS = setOf(
            "de", "den", "der", "het", "the", "la", "le", "van", "in", "op", "aan", "ten", "ter",
            "straat", "street", "road", "laan", "weg", "plein", "singel", "gracht", "dijk", "kade",
            "avenue", "ave", "lane", "drive", "boulevard", "blvd", "st", "str",
            "nederland", "netherlands", "belgie", "belgium", "deutschland", "germany",
        )

        private val WHITESPACE = Regex("""\s+""")

        private val TOKEN_SPLIT = Regex("""[^\p{L}\p{N}]+""")

        /** A lowercased Dutch postcode with or without its space: `1017 ga`, `1017ga`. */
        private val DUTCH_POSTCODE = Regex("""\b([1-9]\d{3})\s?([a-z]{2})\b""")

        /** A lowercased country name as the last comma-separated part of an address. */
        private val TRAILING_COUNTRY = Regex(
            """,\s*(the netherlands|netherlands|nederland|holland|belgië|belgie|belgium|belgique|""" +
                """deutschland|germany|duitsland|france|frankrijk)\s*\.?\s*$""",
        )

        private const val TAG = "GeocodeChain"
    }
}
