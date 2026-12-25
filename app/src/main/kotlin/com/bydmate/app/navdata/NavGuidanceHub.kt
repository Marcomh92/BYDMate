package com.bydmate.app.navdata

import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea

/** Unified guidance snapshot: ONE source of truth for both the HUD push loop and the
 *  voice agent's get_route_info. Written by NavA11yFeed (a11y thread) and the
 *  notification listener (binder thread), read from coroutines; hence @Synchronized
 *  writers and a @Volatile snapshot.
 *
 *  Semantics (donor-derived):
 *  - field-wise merge: a partial update never wipes known values;
 *  - active expires 90 s after the last update of any source;
 *  - speed limit has its own 30 s freshness (a limit sign must not outlive its road);
 *  - the maneuver has its own 30 s freshness (a passed turn must not outlive its balloon),
 *    counted only once a source spoke without a maneuver: silent sources expire nothing (#301);
 *  - a read naming another next street without a maneuver of its own drops the held one at
 *    once (#294: a stale arrow outlived its street); a read without a street keeps it (#198);
 *  - a read without a maneuver whose distance jumped up, by 50 m or more and to twice the held
 *    one or more, drops the held one at once too (#294); a rounding step never doubles it;
 *  - a Navigator-window read WITHOUT guidance widgets ends nothing, as in the donor: on some
 *    cars the window loses its widgets mid-route (issue #199), so only silence ends a route;
 *  - a read whose widgets are there but carry no text keeps the route alive (keepAlive);
 *  - route facts live in their own optional record with a 90 s TTL and never activate guidance;
 *    facts-only updates never switch/reset another family's active route;
 *  - switching the guidance family (Yandex <-> Google) drops the previous route's guidance,
 *    route facts and route stats together so fields from two apps are never mixed;
 *  - route memory outlives those expiries: the newest route evidence and its facts are kept so
 *    silence alone never ends a route. [reportedRoute] serves the live data, or the remembered
 *    route marked stale for [STALE_ROUTE_MS]; [forgetRoute] drops it once an end was decided and
 *    ignores evidence stamped at or before that moment; the removal stamp
 *    ([noteNotificationRemoved]) records that a family's guidance notification is gone, the
 *    end signal for the route watcher;
 *  - a Google route's destination is not part of its guidance: it is captured from the screen
 *    before it ([GoogleDestinationTracker]) and laid over the facts on read, never stored in them.
 *    It outlives silence and ends with the route (notification removed, [forgetRoute], a Yandex
 *    route, a new start). A destination a source reports itself wins.
 *
 *  A route's start and end are one HUD trace line each, the end followed by one route-summary
 *  line of [NavRouteStats] counters: reads and frames are counted, never traced one by one. */
@Suppress("TooManyFunctions") // the sources' writers, the expiries and the route's counters, kept in one place
object NavGuidanceHub {
    private const val TAG = "NavGuidanceHub"
    const val ACTIVE_TIMEOUT_MS = 90_000L
    const val SPEED_LIMIT_TIMEOUT_MS = 30_000L
    /** Maneuver freshness. The donor holds an a11y maneuver 10 s (20 s while a distance
     *  is known) and then falls back to its SEPARATE notification-enum maneuver; here both
     *  lanes write one merged field, and the notification lane refreshes maneuverGaodeMs
     *  only when it parsed a maneuver AND a11y is not fresher - so the donor's window
     *  would drop the arrow during an a11y blind spell. 30 s, same as the speed limit.
     *  The age counts only once a source entered the hub without merging a maneuver after the
     *  held one was read (a read without a maneuver, a keep-alive, an empty or ignored
     *  notification, a no-guidance read): a car standing before its turn while the Navigator
     *  posts nothing keeps the arrow (#301) until [ACTIVE_TIMEOUT_MS] ends the route. */
    const val MANEUVER_TIMEOUT_MS = 30_000L
    /** The least rise of a maneuver-less read's distance over the held one that can mean the
     *  held turn is behind (#294); the read must also be at least twice the held distance. The
     *  margin alone is not enough: the Navigator rounds in steps that grow with the distance
     *  (100 m above 1 km, 1 km above 10 km), so a car standing at a rounding boundary reads
     *  1100 m and then 1200 m with nothing passed. A passed turn is close ahead when it goes,
     *  so the distance to the next maneuver multiplies it. */
    const val DISTANCE_JUMP_M = 50
    const val A11Y_PRIORITY_MS = 10_000L
    /** Route facts stay usable for 90 s after their last update, independent of guidance. */
    const val ROUTE_FACTS_TIMEOUT_MS = 90_000L
    /** How long [reportedRoute] keeps the last known route after the live data expired: ten minutes. */
    const val STALE_ROUTE_MS = 10 * 60 * 1000L

    enum class Source { A11Y, NOTIFICATION }

    /** Which navigator family owns the held snapshot; switching clears the previous route's data. */
    enum class GuidanceFamily { YANDEX, GOOGLE }

    data class Snapshot(
        val active: Boolean = false,
        val maneuverGaode: Int = 0,
        val maneuverGaodeMs: Long = 0L,
        val distanceMeters: Int = 0,
        val road: String = "",
        val etaSeconds: Int = 0,
        val totalDistMeters: Int = 0,
        val speedLimit: Int = 0,
        val speedLimitMs: Long = 0L,
        val lastUpdateMs: Long = 0L,
        // Camera / PNG fields — appended with defaults so existing positional
        // constructors remain valid (fleet-safety rule).
        val maneuverPng: ByteArray? = null,
        val cameraAlert: String = "",
        val cameraDistanceMeters: Int = 0,
        val cameraIconPng: ByteArray? = null,
        // Where the held maneuver was read (#294): Source name and the raw input behind the code.
        val maneuverSource: String = "",
        val maneuverRaw: String = "",
        val routeFacts: NavRouteFacts = NavRouteFacts(),
    )

    /** Rich notification payload (donor listener merge). applyCamera=false is the
     *  extras fallback - extras carry no camera info, previous camera state persists. */
    data class RichUpdate(
        val maneuverGaode: Int = 0,
        val distanceMeters: Int = 0,
        val road: String = "",
        val etaSeconds: Int = 0,
        val totalDistMeters: Int = 0,
        val maneuverPng: ByteArray? = null,
        val cameraAlert: String = "",
        val cameraDistanceMeters: Int = 0,
        val cameraIconPng: ByteArray? = null,
        val applyCamera: Boolean = true,
        val maneuverRaw: String = "",
        val arrivalTime: String = "",
    )

    @Volatile private var current = Snapshot()
    @Volatile private var family: GuidanceFamily? = null
    // Route memory, read and written under the hub lock: the newest route evidence and its facts
    // outlive the 90 s expiries so silence alone never decides that a route ended.
    private var lastRouteSeenMs = 0L
    private var lastRouteFacts = NavRouteFacts()
    private var lastRouteFamily: GuidanceFamily? = null
    private var routeForgottenMs = 0L
    private var notificationRemovedMs = 0L
    private var notificationRemovedFamily: GuidanceFamily? = null
    @Volatile private var lastA11yMs = 0L
    private var lastNotifMs = 0L
    private val destinations = GoogleDestinationTracker()
    private val stats = NavRouteStats()
    private var a11yBlindNow = false
    /** The last genuine next street, apart from the displayed road a current-street fallback
     *  also overwrites: the street-change drop compares against this one only (#294). */
    private var nextStreet = ""
    /** The source of the last read that set the distance: the distance-jump drop compares
     *  within one source only, the two round distances differently (#294). */
    private var distanceSource: Source? = null
    /** True once a source entered the hub without merging a maneuver since the held one was
     *  read: only then [MANEUVER_TIMEOUT_MS] applies (#301). */
    private var maneuverExpiryArmed = false

    /** The HUD way (1..3) the output runs, 0 while it is off: for the route-summary line only. */
    @Volatile var hudWay: Int = 0

    /** [hudWay] label of the gateway-less path (#301, Amap adapter to the cluster card); not a way from settings. */
    const val WAY_AMAP_CLUSTER = 10

    /** Whether the gateway-less cluster path (#301) runs: only there a fresh a11y read lets a
     *  notification's arrow in (#325). */
    private var gatewaylessClusterPath = false
    /** The latest a11y read found the maneuver node without a description (#325, Navigator 24.x). */
    private var lastA11yUndescribed = false
    /** Both of the above: a fresh a11y read takes a notification's arrow; logged on change only. */
    private var notifManeuverLane = false

    @Synchronized
    fun setGatewaylessClusterPath(active: Boolean) {
        gatewaylessClusterPath = active
        noteNotifManeuverLane()
    }

    /** One log line per switch of [notifManeuverLane], never per read. */
    private fun noteNotifManeuverLane() {
        val on = gatewaylessClusterPath && lastA11yUndescribed
        if (on == notifManeuverLane) return
        notifManeuverLane = on
        Log.i(TAG, "notification arrow lane ${if (on) "on" else "off"} (#325): " +
            "gatewayless=$gatewaylessClusterPath a11y_undescribed=$lastA11yUndescribed")
    }

    /** Trace id of the last guidance-off line: the cause a disarm that follows it links to. */
    @Volatile var lastOffTraceId: Long = 0L
        private set

    /** Returns a deactivated copy with PNG/camera fields cleared. Used in all places
     *  where active is set to false so HUD/agent never see a stale camera overlay. */
    private fun deactivated(s: Snapshot): Snapshot = s.copy(
        active = false,
        maneuverPng = null,
        cameraAlert = "",
        cameraDistanceMeters = 0,
        cameraIconPng = null,
        routeFacts = NavRouteFacts(),
    )

    // @Synchronized because expiry writes back: an unsynchronized write here could
    // clobber a concurrent update() with a stale copy.
    @Synchronized
    fun snapshot(nowMs: Long = System.currentTimeMillis()): Snapshot {
        var s = current
        rememberRoute(s)
        if (s.active && nowMs - s.lastUpdateMs > ACTIVE_TIMEOUT_MS) {
            val ended = s
            s = deactivated(s)
            current = s
            family = null
            Log.i(TAG, "guidance inactive: no source updated for ${ACTIVE_TIMEOUT_MS / 1000}s")
            traceOff(OFF_SILENCE, ended, nowMs)
        }
        if (s.speedLimit > 0 && nowMs - s.speedLimitMs > SPEED_LIMIT_TIMEOUT_MS) {
            s = s.copy(speedLimit = 0)
            current = s
        }
        // A maneuver is never overwritten by a "no maneuver" read (the field-wise merge
        // keeps prev), so without an age limit a passed turn stays on the glass for the
        // rest of the route. Icon goes with it: donor sends no f8 without a maneuver.
        // Distance is NOT reset - the donor keeps counting it down in that state too.
        if (maneuverExpired(s, nowMs)) {
            if (s.active) {
                stats.expiries++
                Trace.event(TraceArea.HUD, "maneuver-expired", "after_s" to ((nowMs - s.maneuverGaodeMs) / 1000).toInt(),
                    "src" to s.maneuverSource.ifEmpty { "na" })
            }
            s = s.copy(maneuverGaode = 0, maneuverPng = null, maneuverSource = "", maneuverRaw = "")
            current = s
            Log.i(TAG, "maneuver expired: no maneuver read for ${MANEUVER_TIMEOUT_MS / 1000}s")
        }
        if (s.routeFacts.hasData && s.routeFacts.updatedAtMs > 0L &&
            nowMs - s.routeFacts.updatedAtMs > ROUTE_FACTS_TIMEOUT_MS
        ) {
            s = s.copy(routeFacts = NavRouteFacts())
            if (!s.active) family = null
            current = s
        }
        if (family != GuidanceFamily.GOOGLE || (!s.active && !s.routeFacts.hasData)) return s
        return s.copy(routeFacts = withCapturedDestination(s.routeFacts, nowMs))
    }

    /** [facts] with the captured Google destination, unless a source reported one itself. */
    private fun withCapturedDestination(facts: NavRouteFacts, nowMs: Long): NavRouteFacts = facts.copy(
        destination = facts.destination.ifBlank { destinations.destination(nowMs) },
        replacedRouteStartedMs = destinations.replacedRouteStartedMs(nowMs),
    )

    /**
     * A Google Maps screen shows [destination]: a directions preview with [stops] destinations, or
     * a place page when [isPreview] is false. A candidate only, see [GoogleDestinationTracker].
     */
    @Synchronized
    fun sightGoogleDestination(
        destination: String,
        nowMs: Long = System.currentTimeMillis(),
        stops: Int = 1,
        isPreview: Boolean = true,
    ) {
        destinations.sight(destination, nowMs, stops, isPreview)
    }

    /** The driver clicked a Start control in Google Maps. */
    @Synchronized
    fun noteGoogleStart(nowMs: Long = System.currentTimeMillis()) {
        destinations.startClicked(nowMs)
    }

    /** The app launched a guided Google route; a null [destination] means it has no readable name. */
    @Synchronized
    fun noteGoogleLaunch(destination: String?, nowMs: Long = System.currentTimeMillis()) {
        destinations.launched(GoogleMapsDestinationReader.sanitize(destination.orEmpty()), nowMs)
    }

    /** True while a Google route with guidance or facts has not ended. */
    @Synchronized
    fun isGoogleRouteEstablished(nowMs: Long = System.currentTimeMillis()): Boolean =
        destinations.isEstablished(nowMs)

    /** Which navigator family currently owns the hub snapshot, or null when none is active. */
    @Synchronized
    fun activeFamily(): GuidanceFamily? = family

    /**
     * A route the hub reports: [facts] are the live route facts (possibly empty while guidance
     * alone is active) or, when [isStale], the last known ones; [family] is the navigator that
     * reported it; [isStale] is true when the live hub data expired.
     */
    data class ReportedRoute(val facts: NavRouteFacts, val family: GuidanceFamily?, val isStale: Boolean)

    /**
     * The route the hub reports now, or one it reported within [STALE_ROUTE_MS] while the live
     * guidance and facts have expired (silence never ends a route); null when neither holds or
     * the route was forgotten with [forgetRoute].
     */
    @Synchronized
    fun reportedRoute(nowMs: Long = System.currentTimeMillis()): ReportedRoute? {
        val s = snapshot(nowMs)
        val liveSeenMs = maxOf(if (s.active) s.lastUpdateMs else 0L, s.routeFacts.updatedAtMs)
        if ((s.active || s.routeFacts.hasData) && liveSeenMs > routeForgottenMs) {
            return ReportedRoute(s.routeFacts, family ?: lastRouteFamily, isStale = false)
        }
        if (lastRouteSeenMs <= 0L || nowMs - lastRouteSeenMs > STALE_ROUTE_MS) return null
        val facts = if (lastRouteFamily == GuidanceFamily.GOOGLE) {
            withCapturedDestination(lastRouteFacts, nowMs)
        } else {
            lastRouteFacts
        }
        return ReportedRoute(facts, lastRouteFamily, isStale = true)
    }

    /** When [forFamily]'s route was last seen (active guidance or facts), 0 when it never was or was forgotten. */
    @Synchronized
    fun routeLastSeenMs(forFamily: GuidanceFamily): Long =
        if (lastRouteFamily == forFamily) lastRouteSeenMs else 0L

    /** When [forFamily]'s guidance notification was last seen removed, 0 when it never was. */
    @Synchronized
    fun notificationRemovedAtMs(forFamily: GuidanceFamily): Long =
        if (notificationRemovedFamily == forFamily) notificationRemovedMs else 0L

    /**
     * Stamps that [forFamily]'s guidance notification is gone. Independent of which lane merged
     * the route facts, so the end signal does not depend on [clearRouteFacts] provenance.
     */
    @Synchronized
    fun noteNotificationRemoved(forFamily: GuidanceFamily, nowMs: Long = System.currentTimeMillis()) {
        notificationRemovedFamily = forFamily
        notificationRemovedMs = nowMs
        if (forFamily == GuidanceFamily.GOOGLE) destinations.notificationRemoved(nowMs)
    }

    /** Drops the remembered route after its end was decided, so the same route is not reported or ended twice. */
    @Synchronized
    fun forgetRoute(nowMs: Long = System.currentTimeMillis()) {
        routeForgottenMs = nowMs
        lastRouteSeenMs = 0L
        lastRouteFacts = NavRouteFacts()
        destinations.routeEnded()
    }

    /** Remembers the newest route evidence of [s] (not older than the last [forgetRoute]). */
    private fun rememberRoute(s: Snapshot) {
        val activeMs = if (s.active) s.lastUpdateMs else 0L
        val seenMs = maxOf(activeMs, s.routeFacts.updatedAtMs)
        if (seenMs <= 0L || seenMs < lastRouteSeenMs || seenMs <= routeForgottenMs) return
        lastRouteSeenMs = seenMs
        lastRouteFamily = family ?: lastRouteFamily
        if (s.routeFacts.hasData) lastRouteFacts = s.routeFacts
    }

    /** The held maneuver is past [MANEUVER_TIMEOUT_MS] and a source spoke without one since it
     *  was read (#301); a route that ended takes its maneuver with it either way. */
    private fun maneuverExpired(s: Snapshot, nowMs: Long): Boolean {
        if (s.maneuverGaode <= 0 || nowMs - s.maneuverGaodeMs <= MANEUVER_TIMEOUT_MS) return false
        return maneuverExpiryArmed || !s.active
    }

    /** The stored active flag as it is, without applying any expiry: for field diagnostics that
     *  must not write hub state the way [snapshot] does. */
    fun isActiveNow(): Boolean = current.active

    @Synchronized
    fun update(data: NavGuidance, source: Source, nowMs: Long = System.currentTimeMillis()) {
        applyGuidance(data, source, nowMs, GuidanceFamily.YANDEX, "yandex_${source.label()}")
    }

    /** Google Maps a11y entry: its panel feeds a separate family so Yandex fields never leak in. */
    @Synchronized
    fun updateGoogle(data: NavGuidance, nowMs: Long = System.currentTimeMillis()) {
        applyGuidance(
            data, Source.A11Y, nowMs, GuidanceFamily.GOOGLE,
            data.routeFacts.source.ifBlank { "google_a11y" },
        )
    }

    /**
     * Route facts from a notification-only or a11y-only read: updates the family's facts without
     * activating guidance, so a notification summary cannot make the HUD claim a maneuver.
     */
    @Synchronized
    fun updateRouteFacts(
        facts: NavRouteFacts,
        family: GuidanceFamily = GuidanceFamily.YANDEX,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!facts.hasData) return
        val existingFamily = this.family
        // A facts-only read from another family must never deactivate/reset an active route.
        if (existingFamily != null && existingFamily != family && current.active) return
        switchFamily(family, nowMs)
        if (family == GuidanceFamily.GOOGLE) destinations.routeEvidence(nowMs, facts.remainingDistanceMeters)
        current = current.copy(routeFacts = mergeRouteFacts(current.routeFacts, facts, nowMs))
    }

    /**
     * Drops the family's route facts, e.g. when the Google Maps navigation notification goes.
     * When [source] is supplied only a record whose last merging lane carries that source prefix
     * is cleared; a record last written by another lane is left untouched. Provenance is
     * record-level (see [NavRouteFacts]), so clearing a record last written by the notification
     * drops fields merged from other lanes; the a11y feed refreshes its own facts on the next read.
     */
    @Synchronized
    fun clearRouteFacts(
        family: GuidanceFamily = GuidanceFamily.GOOGLE,
        source: String? = null,
    ) {
        if (this.family != null && this.family != family) return
        if (source != null && !current.routeFacts.source.startsWith(source)) return
        if (!current.routeFacts.hasData) return
        current = current.copy(routeFacts = NavRouteFacts())
        if (!current.active) this.family = null
    }

    private fun applyGuidance(
        data: NavGuidance,
        source: Source,
        nowMs: Long,
        targetFamily: GuidanceFamily,
        factsSource: String,
    ) {
        switchFamily(targetFamily, nowMs)
        noteGoogleGuidance(data, targetFamily, nowMs)
        val prev = dropOnDistanceJump(
            dropOnStreetChange(current, data.maneuverGaode, if (data.roadIsNextStreet) data.road else "", source),
            data.maneuverGaode, data.distanceMeters, source, nowMs,
        )
        maneuverExpiryArmed = data.maneuverGaode <= 0
        if (!prev.active) {
            Log.i(TAG, "guidance active (source=$source)")
            traceOn(source, nowMs)
        } else {
            stats.refreshed(nowMs - prev.lastUpdateMs)
        }
        if (source == Source.A11Y) stats.a11yGuidance++
        countRead(prev, data.maneuverGaode, data.distanceMeters)
        val merged = prev.copy(
            active = true,
            maneuverGaode = if (data.maneuverGaode > 0) data.maneuverGaode else prev.maneuverGaode,
            maneuverGaodeMs = if (data.maneuverGaode > 0) nowMs else prev.maneuverGaodeMs,
            maneuverSource = if (data.maneuverGaode > 0) source.label() else prev.maneuverSource,
            maneuverRaw = if (data.maneuverGaode > 0) data.maneuverRaw else prev.maneuverRaw,
            distanceMeters = if (data.distanceMeters > 0) data.distanceMeters else prev.distanceMeters,
            road = data.road.ifEmpty { prev.road },
            etaSeconds = if (data.etaSeconds > 0) data.etaSeconds else prev.etaSeconds,
            totalDistMeters = if (data.totalDistMeters > 0) data.totalDistMeters else prev.totalDistMeters,
            speedLimit = if (data.speedLimit > 0) data.speedLimit else prev.speedLimit,
            speedLimitMs = if (data.speedLimit > 0) nowMs else prev.speedLimitMs,
            lastUpdateMs = nowMs,
        )
        current = withDerivedFacts(merged, data, factsSource, nowMs)
        if (source == Source.A11Y) {
            lastA11yMs = nowMs
            lastA11yUndescribed = data.maneuverUndescribed
            noteNotifManeuverLane()
        }
    }

    private fun noteGoogleGuidance(data: NavGuidance, targetFamily: GuidanceFamily, nowMs: Long) {
        if (targetFamily != GuidanceFamily.GOOGLE) return
        val remainingMeters = data.routeFacts.remainingDistanceMeters.takeIf { it > 0 } ?: data.totalDistMeters
        destinations.routeEvidence(nowMs, remainingMeters)
    }

    private fun withDerivedFacts(
        snapshot: Snapshot,
        data: NavGuidance,
        defaultSource: String,
        nowMs: Long,
    ): Snapshot {
        val incoming = NavRouteFacts(
            destination = data.routeFacts.destination,
            remainingTimeSec = data.routeFacts.remainingTimeSec.takeIf { it > 0 } ?: data.etaSeconds,
            remainingDistanceMeters = data.routeFacts.remainingDistanceMeters.takeIf { it > 0 }
                ?: data.totalDistMeters,
            arrivalTime = data.routeFacts.arrivalTime,
            source = data.routeFacts.source.ifBlank { defaultSource },
        )
        if (!incoming.hasData) return snapshot
        return snapshot.copy(routeFacts = mergeRouteFacts(snapshot.routeFacts, incoming, nowMs))
    }

    private fun mergeRouteFacts(prev: NavRouteFacts, incoming: NavRouteFacts, nowMs: Long): NavRouteFacts {
        if (!incoming.hasData) return prev
        return NavRouteFacts(
            destination = incoming.destination.ifBlank { prev.destination },
            remainingTimeSec = incoming.remainingTimeSec.takeIf { it > 0 } ?: prev.remainingTimeSec,
            remainingDistanceMeters = incoming.remainingDistanceMeters.takeIf { it > 0 }
                ?: prev.remainingDistanceMeters,
            arrivalTime = incoming.arrivalTime.ifBlank { prev.arrivalTime },
            source = incoming.source.ifBlank { prev.source },
            updatedAtMs = nowMs,
        )
    }

    /** Switching between Yandex and Google drops the old route's guidance and facts together. */
    private fun switchFamily(target: GuidanceFamily, nowMs: Long) {
        val old = family
        if (old == target) return
        if (target == GuidanceFamily.YANDEX) destinations.routeEnded()
        if (old != null) {
            val prev = current
            if (prev.active) {
                Log.i(TAG, "guidance inactive: source changed ($old -> $target)")
                traceOff(OFF_FAMILY_SWITCH, prev, nowMs)
            }
            current = Snapshot()
            lastRouteSeenMs = 0L
            lastRouteFacts = NavRouteFacts()
            stats.reset(0L)
            lastA11yMs = 0L
            lastNotifMs = 0L
            nextStreet = ""
            distanceSource = null
            maneuverExpiryArmed = false
            lastA11yUndescribed = false
            notifManeuverLane = false
        }
        family = target
    }

    /**
     * Rich notification entry (spec §6). While an a11y update is fresher than
     * A11Y_PRIORITY_MS the guidance fields are ignored (a11y wins the field race),
     * but side effects ALWAYS apply: active=true, lastUpdateMs, camera merge. Camera two-stage rule mirrors the donor listener:
     * alert replaces; empty alert clears distance/icon; non-empty keeps prev gaps.
     * #325: on the gateway-less path, while the fresh a11y read shows the maneuver node without a
     * description, the notification's arrow alone is taken; the a11y fields stay.
     */
    @Synchronized
    fun updateFromNotification(rich: RichUpdate, nowMs: Long = System.currentTimeMillis()) {
        // #170: the first player notification after Alice interrupts guidance often has
        // no navigation payload at all (extras fallback returns an all-empty RichUpdate).
        // Activating the hub on that carries no maneuver/distance, so displayDistance()
        // clamps 0 up to its 11 m floor and the HUD flashes a bogus "11m". A truly empty
        // update must be a no-op: leave active/lastUpdateMs untouched.
        if (rich.maneuverGaode == 0 && rich.distanceMeters == 0 && rich.road.isEmpty() &&
            rich.etaSeconds == 0 && rich.totalDistMeters == 0 && rich.cameraAlert.isEmpty()
        ) {
            if (rich.arrivalTime.isNotBlank() && family != GuidanceFamily.GOOGLE) {
                if (family == null) family = GuidanceFamily.YANDEX
                current = current.copy(
                    routeFacts = mergeRouteFacts(
                        current.routeFacts,
                        NavRouteFacts(arrivalTime = rich.arrivalTime, source = "yandex_notification"),
                        nowMs,
                    ),
                )
            }
            if (current.active) stats.notifEmpty++
            maneuverExpiryArmed = true
            return
        }
        switchFamily(GuidanceFamily.YANDEX, nowMs)
        val prev = current
        if (!prev.active) {
            Log.i(TAG, "guidance active (source=NOTIFICATION)")
            traceOn(Source.NOTIFICATION, nowMs)
        } else {
            stats.refreshed(nowMs - prev.lastUpdateMs)
        }
        lastNotifMs = nowMs
        val a11yFresh = lastA11yMs != 0L && nowMs - lastA11yMs <= A11Y_PRIORITY_MS
        val arrowOnly = a11yFresh && notifManeuverLane && rich.maneuverGaode > 0
        when {
            arrowOnly -> {
                stats.notifMan++
                countRead(prev, rich.maneuverGaode, 0)
            }
            a11yFresh -> stats.notifIgnored++
            else -> {
                stats.notifRich++
                countRead(prev, rich.maneuverGaode, rich.distanceMeters)
            }
        }
        maneuverExpiryArmed = !arrowOnly && (a11yFresh || rich.maneuverGaode <= 0)
        val base = guidanceFields(prev, rich, a11yFresh, arrowOnly, nowMs)
        val withFacts = withNotificationFacts(base, rich, a11yFresh, nowMs)
        current = withNotificationCamera(withFacts, prev, rich).copy(active = true, lastUpdateMs = nowMs)
    }

    private fun withNotificationFacts(
        base: Snapshot,
        rich: RichUpdate,
        a11yFresh: Boolean,
        nowMs: Long,
    ): Snapshot {
        val facts = NavRouteFacts(
            remainingTimeSec = if (!a11yFresh) rich.etaSeconds else 0,
            remainingDistanceMeters = if (!a11yFresh) rich.totalDistMeters else 0,
            arrivalTime = rich.arrivalTime,
            source = "yandex_notification",
        )
        if (!facts.hasData) return base
        return base.copy(routeFacts = mergeRouteFacts(base.routeFacts, facts, nowMs))
    }

    private fun withNotificationCamera(base: Snapshot, prev: Snapshot, rich: RichUpdate): Snapshot =
        base.copy(
            cameraAlert = if (rich.applyCamera) rich.cameraAlert else prev.cameraAlert,
            cameraDistanceMeters = when {
                !rich.applyCamera -> prev.cameraDistanceMeters
                rich.cameraAlert.isEmpty() -> 0
                else -> rich.cameraDistanceMeters.takeIf { it > 0 } ?: prev.cameraDistanceMeters
            },
            cameraIconPng = when {
                !rich.applyCamera -> prev.cameraIconPng
                rich.cameraAlert.isEmpty() -> null
                else -> rich.cameraIconPng ?: prev.cameraIconPng
            },
        )

    /** The guidance fields a notification leaves: a fresh a11y read keeps its own, save the arrow
     *  of [arrowOnly] (#325); otherwise the notification merges field-wise after the drops. */
    private fun guidanceFields(
        prev: Snapshot, rich: RichUpdate, a11yFresh: Boolean, arrowOnly: Boolean, nowMs: Long,
    ): Snapshot {
        val held = if (a11yFresh) prev else dropOnDistanceJump(
            dropOnStreetChange(prev, rich.maneuverGaode, rich.road, Source.NOTIFICATION),
            rich.maneuverGaode, rich.distanceMeters, Source.NOTIFICATION, nowMs,
        )
        return when {
            // No drop on this lane: the a11y reads own the distance and drop or expire the arrow.
            arrowOnly -> prev.copy(
                maneuverGaode = rich.maneuverGaode,
                maneuverGaodeMs = nowMs,
                maneuverSource = Source.NOTIFICATION.label(),
                maneuverRaw = rich.maneuverRaw,
                maneuverPng = rich.maneuverPng ?: prev.maneuverPng,
            )
            a11yFresh -> prev
            else -> held.copy(
                maneuverGaode = if (rich.maneuverGaode > 0) rich.maneuverGaode else held.maneuverGaode,
                maneuverGaodeMs = if (rich.maneuverGaode > 0) nowMs else held.maneuverGaodeMs,
                maneuverSource = if (rich.maneuverGaode > 0) Source.NOTIFICATION.label() else held.maneuverSource,
                maneuverRaw = if (rich.maneuverGaode > 0) rich.maneuverRaw else held.maneuverRaw,
                distanceMeters = if (rich.distanceMeters > 0) rich.distanceMeters else held.distanceMeters,
                road = rich.road.ifEmpty { held.road },
                etaSeconds = if (rich.etaSeconds > 0) rich.etaSeconds else held.etaSeconds,
                totalDistMeters = if (rich.totalDistMeters > 0) rich.totalDistMeters else held.totalDistMeters,
                maneuverPng = rich.maneuverPng ?: held.maneuverPng,
            )
        }
    }

    /** #294: a held maneuver belongs to the next street it was read with. A read that names
     *  another street and carries no maneuver of its own means that turn is behind: the arrow
     *  goes now instead of after [MANEUVER_TIMEOUT_MS]. Without a street on either side nothing
     *  is known and the arrow stays, as on cars whose reads carry it only now and then (#198);
     *  callers pass "" for a road that is only the current-street fallback. Records [road] as the
     *  next street the next read is compared with; a new maneuver takes its own, "" when unknown. */
    private fun dropOnStreetChange(prev: Snapshot, maneuverGaode: Int, road: String, source: Source): Snapshot {
        val street = road.trim()
        val held = nextStreet
        if (maneuverGaode > 0 || street.isNotEmpty()) nextStreet = street
        if (maneuverGaode > 0 || prev.maneuverGaode <= 0) return prev
        if (street.isEmpty() || held.isEmpty() || street == held) return prev
        Log.i(TAG, "maneuver dropped: next street changed without a maneuver " +
            "(held=${prev.maneuverGaode} from ${prev.maneuverSource.ifEmpty { "?" }}, read by ${source.label()})")
        if (prev.active) stats.drops++
        return prev.copy(maneuverGaode = 0, maneuverPng = null, maneuverSource = "", maneuverRaw = "")
    }

    /** #294: on a car whose reads name no next street the passed turn shows only in the distance:
     *  a read without a maneuver, from the source that set the held distance, at least
     *  [DISTANCE_JUMP_M] further away AND at least twice as far means the next maneuver is counted
     *  now, so the arrow goes with its metres instead of after [MANEUVER_TIMEOUT_MS]. Both are
     *  needed: rounding steps grow with the distance and alone exceed the margin above 1 km,
     *  while a passed turn close ahead multiplies the distance. A smaller rise is left to the
     *  expiry, as before. A held maneuver already older than
     *  that is left to the expiry: on a car the output loops take a snapshot about every second,
     *  so an armed expiry has taken such an arrow before the jump read arrives; the read only arms
     *  the expiry, and the next snapshot expires it and counts it as an expiry. Records [source]
     *  as the one the next read's distance is compared within. */
    private fun dropOnDistanceJump(
        prev: Snapshot, maneuverGaode: Int, distanceMeters: Int, source: Source, nowMs: Long,
    ): Snapshot {
        val from = distanceSource
        if (distanceMeters > 0) distanceSource = source
        if (maneuverGaode > 0 || prev.maneuverGaode <= 0) return prev
        if (nowMs - prev.maneuverGaodeMs > MANEUVER_TIMEOUT_MS) return prev
        val heldMeters = prev.distanceMeters
        if (from != source || heldMeters <= 0) return prev
        if (distanceMeters - heldMeters < DISTANCE_JUMP_M || distanceMeters < 2 * heldMeters) return prev
        Log.i(TAG, "maneuver dropped: distance jumped up without a maneuver " +
            "(held=${prev.maneuverGaode} from ${prev.maneuverSource.ifEmpty { "?" }}, read by ${source.label()}, " +
            "${prev.distanceMeters} m to $distanceMeters m)")
        if (prev.active) stats.drops++
        return prev.copy(maneuverGaode = 0, maneuverPng = null, maneuverSource = "", maneuverRaw = "")
    }

    private fun Source.label(): String = name.lowercase()

    /** A Navigator window still shows the guidance widgets but they carry no text (issue #199,
     *  the donor counts such a read as guidance): refreshes the liveness of a route that is
     *  active and not yet expired; never starts or revives one, and touches no other field. */
    @Synchronized
    fun keepAlive(nowMs: Long = System.currentTimeMillis()) {
        maneuverExpiryArmed = true
        val s = current
        if (!s.active || nowMs - s.lastUpdateMs > ACTIVE_TIMEOUT_MS) return
        if (family == GuidanceFamily.GOOGLE) destinations.routeEvidence(nowMs)
        stats.kept++
        stats.refreshed(nowMs - s.lastUpdateMs)
        current = s.copy(lastUpdateMs = nowMs)
    }

    /** Donor removal grace: called by the notification lane's deactivate check when
     *  the guidance notification is gone and nothing refreshed the hub for
     *  ACTIVE_TIMEOUT_MS. Fresh state = no-op. */
    @Synchronized
    fun deactivateFromNotificationGrace(nowMs: Long = System.currentTimeMillis()) {
        maneuverExpiryArmed = true
        val s = current
        if (!s.active) return
        if (nowMs - s.lastUpdateMs < ACTIVE_TIMEOUT_MS) return
        noteNotificationRemoved(family ?: GuidanceFamily.YANDEX, nowMs)
        current = deactivated(s)
        family = null
        Log.i(TAG, "guidance inactive: notification removed, grace expired")
        traceOff(OFF_NOTIF_GRACE, s, nowMs)
    }

    // Counters fed from outside the hub. Each counts only while a route is active, so a finished
    // route's counters stay as they were until the next route starts.

    /** NavA11yFeed: a navigator read without guidance. */
    @Synchronized
    fun countA11yNoGuidance() {
        maneuverExpiryArmed = true
        if (current.active) stats.a11yNoGuidance++
    }

    /** NavA11yFeed: navigator events flow but no window can be read ([blind] true), or it reads again. */
    @Synchronized
    fun a11yBlind(blind: Boolean, nowMs: Long = System.currentTimeMillis()) {
        a11yBlindNow = blind
        maneuverExpiryArmed = true
        if (!current.active) return
        if (blind) stats.blind(nowMs) else stats.seen(nowMs)
    }

    /** The notification listener: a navigator post that carried nothing for the hub. */
    @Synchronized
    fun countNotifEmpty() {
        maneuverExpiryArmed = true
        if (current.active) stats.notifEmpty++
    }

    /** HudPushLoop: one guidance frame and its fireEvent rc. */
    @Synchronized
    fun countFrame(rc: Int) {
        if (current.active) stats.frame(rc)
    }

    /** The route-summary fields of the current route, or of the last one once it ended, as one
     *  line for the dump. Applies no expiry and writes nothing. */
    @Synchronized
    fun routeSummary(nowMs: Long = System.currentTimeMillis()): String {
        if (stats.startMs == 0L) return "(no route)"
        val s = current
        return stats.describe(hudWay, if (s.active) nowMs else s.lastUpdateMs)
    }

    /** A read the hub took: a new maneuver, or a distance without a recognised maneuver. */
    private fun countRead(prev: Snapshot, maneuverGaode: Int, distanceMeters: Int) {
        if (maneuverGaode > 0 && maneuverGaode != prev.maneuverGaode) stats.maneuvers++
        if (UnknownManeuverGate.applies(distanceMeters, maneuverGaode) { true }) stats.unknown++
    }

    private fun traceOn(source: Source, nowMs: Long) {
        stats.reset(nowMs)
        // A route that starts while the a11y feed is blind (guided by notifications) counts it from here.
        if (a11yBlindNow) stats.blind(nowMs)
        Trace.event(TraceArea.HUD, "guidance-on", "src" to source.label())
    }

    /** The route's end, then its summary linked to it; [ended] is the route's last active state. */
    @Suppress("SpreadOperator") // one copy per route
    private fun traceOff(reason: String, ended: Snapshot, nowMs: Long) {
        val endMs = ended.lastUpdateMs
        val id = Trace.event(
            TraceArea.HUD, "guidance-off", "reason" to reason,
            "route_s" to ((endMs - stats.startMs).coerceAtLeast(0L) / 1000).toInt(),
            "last_a11y_ago_s" to agoS(lastA11yMs, nowMs), "last_notif_ago_s" to agoS(lastNotifMs, nowMs),
        )
        lastOffTraceId = id
        Trace.event(TraceArea.HUD, "route-summary", *stats.fields(hudWay, endMs).toTypedArray(), by = id)
    }

    /** Seconds since [ms], `na` when that source never fed the hub. */
    private fun agoS(ms: Long, nowMs: Long): Any = if (ms == 0L) "na" else ((nowMs - ms) / 1000).toInt()

    @Synchronized
    fun reset() {
        current = Snapshot()
        lastRouteSeenMs = 0L
        lastRouteFacts = NavRouteFacts()
        lastRouteFamily = null
        routeForgottenMs = 0L
        notificationRemovedMs = 0L
        notificationRemovedFamily = null
        lastA11yMs = 0L
        lastNotifMs = 0L
        lastOffTraceId = 0L
        a11yBlindNow = false
        nextStreet = ""
        distanceSource = null
        maneuverExpiryArmed = false
        gatewaylessClusterPath = false
        lastA11yUndescribed = false
        notifManeuverLane = false
        family = null
        destinations.reset()
        stats.reset(0L)
    }

    private const val OFF_SILENCE = "silence-90s"
    private const val OFF_NOTIF_GRACE = "notif-grace"
    private const val OFF_FAMILY_SWITCH = "family-switch"
}
