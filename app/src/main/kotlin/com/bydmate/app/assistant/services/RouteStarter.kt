package com.bydmate.app.assistant.services

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.GoogleMapsUris
import com.bydmate.app.agent.nav.LegacyNavigationProvider
import com.bydmate.app.agent.nav.NavigationCommand
import com.bydmate.app.agent.nav.NavigationProvider
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationResult
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.agent.nav.guidanceFamily
import com.bydmate.app.agent.nav.parseRouteCoordinates
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.NavigatorAppsPort
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteAssessment
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteMode
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.ports.hasHouseNumber
import com.bydmate.app.assistant.ports.shouldRouteSlotByText
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.NavigateSplitFlow
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.automation.SplitRestorer
import com.bydmate.app.data.camera.CameraStateMonitor
import com.bydmate.app.media.GoogleMapsScreen
import com.bydmate.app.media.GoogleMapsScreenReader
import com.bydmate.app.media.GoogleMapsStartButton
import com.bydmate.app.media.NaviGoButton
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitStartResult
import com.bydmate.app.util.AppStrings
import java.util.Locale
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [RouteLauncherPort] over `agent.nav`: the one route-start path for `navigate`, entity-card
 * buttons and the offline voice commands (Section 4.13, AV-10).
 *
 * Launch rules:
 * - the configured navigator is honored through [NavigationProviderResolver] (Google Maps by
 *   default; Google Maps variants are resolved by [GoogleMapsPackageResolver] per INV-315);
 * - `app` is honored only when it names a navigator that is installed;
 * - coordinates go to the provider as `lat,lon`; a text-only destination goes as its query text,
 *   which real navigation starts on Google Maps and which legacy navigators can only search;
 * - `via` waypoints on other navigators use the provider's own waypoint support; a navigator
 *   without waypoint support reports [RouteLaunchFailure.UNSUPPORTED] instead of starting a
 *   route without them; stops the navigator dropped from its route link are reported as
 *   warnings, never hidden;
 * - multi-stop routes on Google Maps follow [googleMultistopMode]: `legs` launches
 *   single-destination guidance to the first stop and records the full route plan in
 *   [NavigationStateStore] so [RouteLegAdvancer] can advance stop by stop and `add_stop` can
 *   append to the plan before the final destination without relaunching; `native` opens the
 *   directions preview with all stops and presses Google Maps' Start button, reporting the
 *   preview shown (never a failure) when the press or its guidance confirmation does not
 *   complete; a single destination without stops keeps the auto-start deep link in both modes;
 * - `add_stop` requires a live tracked route (young, non-blank destination; read through
 *   [liveForRouteRead] so another navigator's hub guidance never hides it); on a Google plan it
 *   uses the tracked plan's recorded `strategy` (not the current setting) and appends to the
 *   pending stops when the plan still has stops and relaunches to the new stop when already
 *   heading to the final destination, while active Google guidance or notification-only
 *   route facts without any tracked plan ask for the final destination
 *   ([RouteLaunchFailure.NEEDS_FINAL_DESTINATION]); other
 *   navigators re-issue the whole route through the provider (INV-307); there is no `clear`
 *   command; the plan read, update and launch decision run under the shared [RoutePlanLock] so
 *   an in-flight leg advance cannot lose or interleave an `add_stop`;
 * - route state is committed only by a successful launch, inside the providers, through
 *   [NavigationStateStore] (INV-327); after a successful start the tracked destination is
 *   relabelled with the destination's label and carries the destination's coordinates from the
 *   resolution - the resolved point itself, or a text destination re-geocoded through
 *   [GeocodeChain] when the provider stored none - so `route_status`, the route-ended event and
 *   route-relative searches name and locate the place (Appendix A/B); only a house- or
 *   street-precise anchor is accepted (D3.5), explicit coordinates counting as house-level
 *   precise, so a town-level re-geocode leaves the tracked coordinates unknown instead of
 *   arming the arrival gate;
 * - a started route's assessment comes from [TravelTimePort] after the route has launched and
 *   outside the split launch flow, with a [ASSESSMENT_BUDGET_MS] budget: `etaMin` only when the
 *   estimate computed minutes, never invented (Section 4.13); over-budget or failed assessments
 *   omit the range fields instead of blocking the launch or outliving the tool timeout; a
 *   text-only destination is not assessed because no point is known for it; post-launch
 *   re-geocoding and assessment share the remaining time up to
 *   [RouteLaunchRequest.postLaunchDeadlineMs] when the caller sets one;
 * - a start whose destination or stop is text the navigator must resolve, or was flagged
 *   approximate by the resolver, returns [RouteLaunchOutcome.Started.approximate] = true;
 * - the foreground check is scheduled right after the provider launch, while the launch
 *   timestamp is current, and runs in the background; it never blocks or changes the outcome:
 *   when the navigator is not in the foreground within [FOREGROUND_WAIT_MS],
 *   [NavigationEventSink] receives the `navigator did not come to the foreground` event for the
 *   next turn.
 *
 * [launchHomeWork] is the offline "navigate home/work" path (Section 4.17): the slot from
 * [MemoryPort] first; only when no usable slot exists, the saved Home/Work shortcut of the
 * configured navigator is used, and that shortcut only while that navigator is configured
 * (Section 4.13). Its [go][launchHomeWork] flag keeps the offline start-driving distinction: when
 * true, a launch that lands on Yandex Navigator's route preview also presses its own Go button
 * (the one navigator whose start is not in the deep link), so the driver still gets active
 * guidance; providers that start guidance from the link (Google Maps, Waze) ignore it.
 *
 * Every start (including both Home/Work paths) runs through [NavigateSplitFlow], the same
 * split-aware launch the automation navigate action uses: with an active split session the
 * split is exited and restored around the launch (the firmware otherwise recreates the
 * Navigator inside the split root and loses the route), and a requested auto-go is waited for
 * and pressed there through the navigator's start button (Yandex Navigator's Go button, or
 * Google Maps' Start in the `native` multi-stop strategy). A failed launch, a missing or
 * refused press, a stale preview or a split that does not come back ends as
 * [RouteLaunchOutcome.Failure] so the driver hears the failure instead of a false success -
 * except the `native` multi-stop preview (D2.4), whose missing, disconnected or refused Start
 * press or unconfirmed start is reported as [RouteLaunchOutcome.PreviewShown] because the
 * preview itself is real, while a launch that never opened Maps stays a failure.
 *
 * A launch runs in [scope], so one the caller cancels after something was sent still finishes
 * and commits its plan; before that it is cancelled, and after a cancel nothing more is sent.
 *
 * A launch with [RouteLaunchRequest.postLaunchDeadlineMs] returns by that deadline (plus
 * [DEADLINE_GRACE_MS]) whatever is still running. Nothing sent yet: it is cancelled and ends as
 * [RouteLaunchFailure.TIMEOUT]. Already sent: it runs on in [scope], an `add_stop` whose stop is
 * on the tracked route is [RouteLaunchOutcome.StopAdded], anything else
 * [RouteLaunchFailure.OUTCOME_UNKNOWN]. The split restore is owed through [splitRestorer], which
 * automation shares: the next launch takes it over or waits for it. A stop that was added, and a
 * `native` start Google Maps confirmed, stay so when the split does not come back: the outcome
 * only carries a warning.
 *
 * Google Maps route planning (`legs`/`native` starts, the recorded plan and the Google
 * `add_stop` paths) lives in the [GoogleRoutePlan] collaborator this class delegates to.
 *
 * Plain class: the P3 integration round provides it. [events] and [scope] have no defaults, so a
 * forgotten wire is a compile error instead of silently dropped events: [events] is the engine's
 * event-queue sink ([NavigationEventSink.None] only in tests) and [scope] is the application
 * scope the background foreground check runs in. [appStrings], [splitSession],
 * [googleMultistopMode], [navigatorId], [planLock] and [splitRestorer] are wired by DI;
 * standalone tests may omit them (the reason text falls back to the app context strings, no split session is seen,
 * the `legs` strategy is used, Google Maps is assumed to be the configured navigator for the
 * D3.4 slot routing rule and the starter uses its own [RoutePlanLock]).
 * [nowMs], [foregroundPackagesSince], [shortcutIntentLauncher], [autoGoAccessibilityConnected],
 * [autoGoButtonVisible], [autoGoClick], [googleStartButtonVisible], [googleStartButtonClick],
 * [googleScreen], [routeLaunchWait], [lateStartWait], [splitActivePair], [splitExit] and
 * [splitRestore] are seams for deterministic tests.
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // DI dependencies and one helper per resolution step, strategy and navigator family
class RouteStarter(
    private val context: Context,
    private val resolver: NavigationProviderResolver,
    private val googleMaps: GoogleMapsNavigationProvider,
    private val googlePackages: GoogleMapsPackageResolver,
    private val state: NavigationStateStore,
    private val launcher: NavigationUriLauncher,
    private val navigatorApps: NavigatorAppsPort,
    private val geocode: GeocodeChain,
    private val travelTime: TravelTimePort,
    private val memory: MemoryPort,
    private val events: NavigationEventSink,
    private val scope: CoroutineScope,
    private val appStrings: AppStrings? = null,
    private val splitSession: SplitSessionManager? = null,
    private val googleMultistopMode: () -> GoogleMultistopMode = { GoogleMultistopMode.LEGS },
    /** Configured navigator id from `AssistantSettings.routeNavigator`; decides the D3.4 slot routing rule. */
    private val navigatorId: () -> String = { RouteNavigatorUris.GOOGLE },
    /**
     * Shared lock serializing plan mutations between `add_stop` and the watcher's
     * [RouteLegAdvancer] / native stop progress; DI passes the [RoutePlanLock] singleton, a
     * standalone starter gets its own.
     */
    private val planLock: RoutePlanLock = RoutePlanLock(),
    private val splitRestorer: SplitRestorer = SplitRestorer(scope),
) : RouteLauncherPort {

    /** Test seam: wall clock for the foreground-check window and event timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Test seam: packages that came to the foreground since the epoch-millisecond argument;
     * defaults to the usage-stats resume event plus the live accessibility window package.
     */
    internal var foregroundPackagesSince: (Long) -> List<String> = { sinceMs -> probeForeground(sinceMs) }

    /** Test seam: starts a Home/Work shortcut intent action pinned to a package; true when started. */
    internal var shortcutIntentLauncher: (String, String) -> Boolean = { action, packageName ->
        startShortcutIntent(action, packageName)
    }

    /** Test seam: the accessibility service is connected and can read the Navigator window. */
    internal var autoGoAccessibilityConnected: () -> Boolean = {
        SteeringWheelKeyService.isConnected && SteeringWheelKeyService.instance != null
    }

    /** Test seam: the Navigator's route preview with its Go button is on screen. */
    internal var autoGoButtonVisible: () -> Boolean = {
        withNavigatorRoot { NaviGoButton.visible(it) }
    }

    /** Test seam: presses the Navigator's Go button; false when absent or refused. */
    internal var autoGoClick: () -> Boolean = {
        withNavigatorRoot { NaviGoButton.click(it) }
    }

    /** Test seam: Google Maps' directions preview with its Start button is on screen. */
    internal var googleStartButtonVisible: () -> Boolean = {
        withGoogleMapsRoots { roots -> roots.any { GoogleMapsStartButton.visible(it) } }
    }

    /** Test seam: presses Google Maps' Start button; false when absent or refused. */
    internal var googleStartButtonClick: () -> Boolean = {
        withGoogleMapsRoots { roots ->
            GoogleMapsStartButton.click(roots.firstOrNull { GoogleMapsStartButton.visible(it) })
        }
    }

    /** Test seam: the pause the split-aware launch and auto-go wait use. */
    internal var routeLaunchWait: suspend (Long) -> Unit = { delay(it) }

    /** Test seam: what the Google Maps windows show, wherever they are (split pane included). */
    internal var googleScreen: () -> GoogleMapsScreen = {
        withGoogleMapsRoots { GoogleMapsScreenReader.read(it) }
    }

    /** Test seam: the pause between two looks of the late Start presser. */
    internal var lateStartWait: suspend (Long) -> Unit = { delay(it) }

    /** Test seam: the split pair standing before a route launch, or null when none is active. */
    internal var splitActivePair: () -> SplitPair? = {
        (splitSession?.state?.value as? SplitSessionState.Active)?.pair
    }

    /** Test seam: exits the active split session; true when it is no longer active. */
    internal var splitExit: suspend () -> Boolean = {
        val session = splitSession
        if (session == null) {
            false
        } else {
            session.exit()
            session.state.value !is SplitSessionState.Active
        }
    }

    /** Test seam: restarts the split pair; true when the split came back. */
    internal var splitRestore: suspend (SplitPair) -> Boolean = { pair ->
        splitSession?.start(pair) == SplitStartResult.OK
    }


    /** Presses Google Maps' Start after a `native` preview was already reported as shown. */
    private val lateStart = GoogleStartPresser(
        scope = scope,
        nowMs = { nowMs() },
        state = state,
        env = object : GoogleStartPresser.Env {
            override fun a11yConnected(): Boolean = autoGoAccessibilityConnected()

            override fun screen(): GoogleMapsScreen = googleScreen()

            override fun buttonVisible(): Boolean = googleStartButtonVisible()

            override fun click(): Boolean = googleStartButtonClick()

            override suspend fun wait(ms: Long) = lateStartWait(ms)
        },
    )

    /** Google Maps multi-stop planning, plan recording and Google `add_stop` paths. */
    private val googlePlan = GoogleRoutePlan(
        state = state,
        nowMs = { nowMs() },
        host = object : GoogleRoutePlanHost {
            override suspend fun splitLaunch(
                go: Boolean,
                launch: suspend () -> RouteLaunchOutcome,
            ): RouteLaunchOutcome = launchWithSplit(go = go, autoGoSupported = false, launch = launch)

            override suspend fun previewLaunch(
                cfg: NavigateSplitFlow.Config,
                launch: suspend () -> RouteLaunchOutcome,
            ): RouteLaunchOutcome = launchWithSplit(
                go = true,
                autoGoSupported = true,
                isGooglePreview = true,
                buttonVisible = googleStartButtonVisible,
                buttonClick = googleStartButtonClick,
                cfg = cfg,
                launch = launch,
            )

            override suspend fun wait(ms: Long) = routeLaunchWait(ms)

            override suspend fun markSent(): Boolean = this@RouteStarter.markSent()

            override fun launchUri(uri: String): RouteLaunchOutcome.Failure? = launchGoogleUri(uri)

            override fun started(
                provider: NavigationProvider,
                destination: RouteDestination,
                warnings: List<String>,
                approximate: Boolean,
            ): RouteLaunchOutcome.Started = startedOutcome(provider, destination, warnings, approximate)

            override suspend fun destinationAnchor(
                destination: RouteDestination,
                deadlineMs: Long?,
            ): RouteAnchor? = this@RouteStarter.destinationAnchor(destination, deadlineMs)

            override suspend fun assess(
                destination: RouteDestination,
                deadlineMs: Long?,
            ): RouteAssessment = assessWithinBudget(destination, deadlineMs)

            override fun checkForeground(providerId: String) =
                this@RouteStarter.checkForeground(providerId)

            override fun restoreTrackedLabel(providerId: String, label: String) =
                restoreTrackedDestinationLabel(providerId, label)
        },
        lateStart = lateStart,
    )

    @Suppress("TooGenericExceptionCaught") // a failing geocode chain falls back to the text itself
    override suspend fun resolveAddress(query: String): AddressResolveOutcome = try {
        timed("address") { geocode.resolve(query) }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "address resolve failed: ${error.javaClass.simpleName}")
        AddressResolveOutcome.Unresolved
    }

    override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome {
        val deadlineMs = request.postLaunchDeadlineMs
        val bound = LaunchBound(deadlineMs)
        currentCoroutineContext().ensureActive()
        // Apart from the caller's job: a sent launch finishes and commits its plan after a cancel,
        // and a step that ignores cancellation cannot hold the caller past the deadline.
        // Undispatched, so a launch that never suspends returns before what it queued runs.
        val context = currentCoroutineContext().minusKey(Job) + bound
        val launching = scope.async(context, CoroutineStart.UNDISPATCHED) { launchNow(request) }
        try {
            if (deadlineMs == null) return launching.await()
            return awaitByDeadline(request, launching, bound, deadlineMs)
        } catch (cancel: CancellationException) {
            if (bound.cancelSends()) launching.cancel()
            throw cancel
        }
    }

    /** Awaits [launching] until [deadlineMs], see the class rules. */
    private suspend fun awaitByDeadline(
        request: RouteLaunchRequest,
        launching: Deferred<RouteLaunchOutcome>,
        bound: LaunchBound,
        deadlineMs: Long,
    ): RouteLaunchOutcome {
        val waitMs = (deadlineMs - nowMs()).coerceAtLeast(0L) + DEADLINE_GRACE_MS
        val finished = withTimeoutOrNull(waitMs) { launching.await() }
        if (finished != null) return finished
        val isNothingSent = bound.closeUnsent()
        Log.i(TAG, "navigate step: deadline reached after ${waitMs}ms, sent=${!isNothingSent}")
        if (!isNothingSent) return unfinishedOutcome(request)
        launching.cancel()
        return RouteLaunchOutcome.Failure(RouteLaunchFailure.TIMEOUT)
    }

    /** What is true about a launch that was sent and has not finished. */
    private fun unfinishedOutcome(request: RouteLaunchRequest): RouteLaunchOutcome {
        val unknown = RouteLaunchOutcome.Failure(RouteLaunchFailure.OUTCOME_UNKNOWN)
        if (request.mode != RouteMode.ADD_STOP) return unknown
        val route = state.current() ?: return unknown
        val isStopTracked = routingText(request.destination) in route.waypoints ||
            googlePlan.isPlanned(route, request.destination)
        if (!isStopTracked) return unknown
        val isGoogle = route.providerId == GoogleMapsNavigationProvider.ID
        return RouteLaunchOutcome.StopAdded(
            provider = providerName(route.providerId),
            destination = request.destination.label,
            mode = route.strategy.wire.takeIf { isGoogle },
            guidingTo = route.currentTarget?.label,
            relaunched = isGoogle,
        )
    }

    @Suppress("TooGenericExceptionCaught") // any unexpected failure becomes a typed launch failure
    private suspend fun launchNow(request: RouteLaunchRequest): RouteLaunchOutcome = try {
        when (request.mode) {
            RouteMode.START -> startRouteWithSource(request)
            RouteMode.ADD_STOP -> addStop(request)
            RouteMode.PREVIEW -> preview(request)
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "route launch failed: ${error.javaClass.simpleName}")
        RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
    }

    /**
     * Starts the driver's Home or Work for the offline voice path (Section 4.17).
     *
     * The slot from [MemoryPort] is used first: its coordinates when it has them, its address
     * text otherwise. On Google Maps a slot whose address contains a house number and whose
     * coordinates are not `EXACT`/`HOUSE` (including legacy slots) routes by the address text
     * instead, so Maps geocodes the full address itself; every other case keeps
     * coordinates-first (D3.4). Each slot resolution logs its shape - coordinates presence,
     * coordinate precision, house-number presence - never the address, coordinates or label
     * (D3.6). Only when no usable slot exists does this fall back to the configured
     * navigator's own saved Home/Work shortcut (Waze favourites; the shortcut action on Yandex
     * Navigator or Yandex Maps). A shortcut falls back to the Yandex Navigator one only when the
     * configured app is not installed, the same fallback routes use; an installed app that
     * refuses the launch fails with [RouteLaunchFailure.LAUNCH_FAILED] instead of opening another
     * navigator behind the driver's back (AV-10). With any other configured navigator and no
     * usable slot there is no shortcut to use and the outcome is [RouteLaunchFailure.NOT_FOUND].
     * A launched shortcut commits the route state with the `Home`/`Work` label, because the
     * shortcut's destination is the app's own saved place.
     *
     * [go] is the offline start-driving flag: true starts guidance where the navigator's deep
     * link only opens the route preview (Yandex Navigator, press its Go button); false (build the
     * route only) leaves the preview for the driver. Default true keeps existing callers' path.
     * A requested auto-go that does not complete, or a split session that does not come back,
     * returns [RouteLaunchFailure.FAILED] instead of reporting a route start that did not
     * surface guidance.
     */
    @Suppress("TooGenericExceptionCaught") // any unexpected failure becomes a typed launch failure
    suspend fun launchHomeWork(slot: HomeWorkSlot, go: Boolean = true): RouteLaunchOutcome = try {
        homeWorkRoute(slot, go)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "home/work launch failed: ${error.javaClass.simpleName}")
        RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
    }

    private suspend fun homeWorkRoute(slot: HomeWorkSlot, go: Boolean): RouteLaunchOutcome {
        when (val outcome = memory.placeSlot(slot.key)) {
            is PlaceSlotOutcome.Found -> slotDestination(slot, outcome.slot)?.let { destination ->
                return launch(RouteLaunchRequest(destination = destination, autoGo = go))
            }
            PlaceSlotOutcome.NotSet -> Unit
            is PlaceSlotOutcome.Failure -> {
                val failure = if (outcome.reason == PortFailure.UNAVAILABLE) {
                    RouteLaunchFailure.UNAVAILABLE
                } else {
                    RouteLaunchFailure.FAILED
                }
                return RouteLaunchOutcome.Failure(failure)
            }
        }
        return launchShortcut(slot, go)
    }

    /**
     * The slot as a destination: on Google Maps an address with a house number whose slot
     * coordinates are not `EXACT`/`HOUSE` routes by the address text (D3.4); otherwise the
     * coordinates when known, the address text when only that exists, null when empty. The
     * slot's shape is logged without address, coordinates or label (D3.6).
     */
    private fun slotDestination(slot: HomeWorkSlot, place: PlaceSlot): RouteDestination? {
        val title = slotTitle(slot, place)
        val lat = place.lat
        val lon = place.lon
        val address = place.address?.trim()?.takeIf { it.isNotEmpty() }
        val routeByText = shouldRouteSlotByText(navigatorId(), address, place.coordPrecision)
        Log.i(
            TAG,
            "slot route: has_coords=${lat != null && lon != null} " +
                "coord_precision=${place.coordPrecision ?: NONE_PRECISION} " +
                "has_house_number=${hasHouseNumber(address.orEmpty())} route_by_text=$routeByText",
        )
        return when {
            routeByText && address != null -> RouteDestination.Text(address, title)
            lat != null && lon != null -> RouteDestination.Coordinates(lat, lon, title)
            address != null -> RouteDestination.Text(address, title)
            else -> null
        }
    }

    /** `Home`/`Work` title of a slot, matching the label format of the destination resolver. */
    private fun slotTitle(slot: HomeWorkSlot, place: PlaceSlot): String {
        val address = place.address?.trim()?.takeIf { it.isNotEmpty() } ?: return slot.display
        return "${slot.display} \u00B7 $address"
    }

    /**
     * The configured navigator's saved Home/Work shortcut. A configured app that is not installed
     * falls back to the Yandex Navigator shortcut - the same fallback
     * [NavigationProviderResolver] applies to routes - and only then; an installed app that
     * refuses the launch fails with [RouteLaunchFailure.LAUNCH_FAILED], never opening another
     * navigator behind the driver's back (AV-10).
     */
    private suspend fun launchShortcut(slot: HomeWorkSlot, go: Boolean): RouteLaunchOutcome {
        val installed = navigatorApps.installedApps().map { it.packageName }.toSet()
        return when (resolver.chosen()) {
            RouteNavigatorUris.WAZE -> if (RouteNavigatorUris.WAZE_PACKAGE in installed) {
                wazeShortcut(slot, go)
            } else {
                navigatorShortcut(slot, installed, go)
            }
            RouteNavigatorUris.MAPS -> {
                val mapsPackages = NavPackages.YANDEX_MAPS.filter { it in installed }
                if (mapsPackages.isEmpty()) {
                    navigatorShortcut(slot, installed, go)
                } else {
                    mapsShortcut(slot, mapsPackages, go)
                }
            }
            RouteNavigatorUris.YANDEX -> navigatorShortcut(slot, installed, go)
            else -> RouteLaunchOutcome.Failure(RouteLaunchFailure.NOT_FOUND)
        }
    }

    private suspend fun wazeShortcut(slot: HomeWorkSlot, go: Boolean): RouteLaunchOutcome =
        launchWithSplit(go = go, autoGoSupported = false) {
            val uri = RouteNavigatorUris.wazeFavorite(slot.key)
            if (launcher.launch(uri, RouteNavigatorUris.WAZE_PACKAGE)) {
                shortcutStarted(RouteNavigatorUris.WAZE, slot)
            } else {
                RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
            }
        }

    private suspend fun mapsShortcut(
        slot: HomeWorkSlot,
        packages: List<String>,
        go: Boolean,
    ): RouteLaunchOutcome = launchWithSplit(go = go, autoGoSupported = false) {
        val action = shortcutAction(slot)
        if (packages.any { packageName -> shortcutIntentLauncher(action, packageName) }) {
            shortcutStarted(RouteNavigatorUris.MAPS, slot)
        } else {
            RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
        }
    }

    private suspend fun navigatorShortcut(slot: HomeWorkSlot, installed: Set<String>, go: Boolean): RouteLaunchOutcome {
        if (RouteNavigatorUris.YANDEX_PACKAGE !in installed) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED)
        }
        return launchWithSplit(go = go, autoGoSupported = true) {
            if (shortcutIntentLauncher(shortcutAction(slot), RouteNavigatorUris.YANDEX_PACKAGE)) {
                shortcutStarted(RouteNavigatorUris.YANDEX, slot)
            } else {
                RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
            }
        }
    }

    private fun shortcutAction(slot: HomeWorkSlot): String =
        "ru.yandex.yandexmaps.action.ROUTE_TO_${slot.name}_SHORTCUT"

    private fun shortcutStarted(navigator: String, slot: HomeWorkSlot): RouteLaunchOutcome {
        state.set(
            NavigationStateStore.Route(
                providerId = navigator,
                destination = slot.display,
                waypoints = emptyList(),
                startedAtMs = nowMs(),
            ),
        )
        checkForeground(navigator)
        return RouteLaunchOutcome.Started(provider = providerName(navigator), destination = slot.display)
    }

    /**
     * Starts a route and, when it started from a calendar event ([RouteLaunchRequest.sourceRef]),
     * stamps that content-free key on the tracked route (Section 4.4.4). Only an event route
     * takes [RoutePlanLock] around its launch and stamp, so no other plan mutation can replace
     * the tracked route between the two; a plain route start runs without the lock (CAL-20).
     */
    private suspend fun startRouteWithSource(request: RouteLaunchRequest): RouteLaunchOutcome {
        val sourceRef = request.sourceRef ?: return startRoute(request)
        return planLock.mutex.withLock {
            val outcome = startRoute(request)
            if (outcome is RouteLaunchOutcome.Started) {
                state.current()?.let {
                    state.set(
                        it.copy(
                            sourceRef = sourceRef,
                            origin = ContentOrigin.PHONE.merge(it.origin),
                        ),
                    )
                }
            }
            outcome
        }
    }

    private suspend fun startRoute(request: RouteLaunchRequest): RouteLaunchOutcome {
        val strategy = googleMultistopMode()
        val provider = resolveProvider(request.app)
            ?: return RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED)
        if (!provider.capabilities.canStart) return RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
        val destination = routingText(request.destination)
        if (destination.isEmpty()) return RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
        val viaStops = request.via.filter { routingText(it).isNotEmpty() }
        val waypoints = viaStops.map(::routingText)
        if (isGooglePlanNavigator(provider)) {
            return when {
                waypoints.isEmpty() -> googlePlan.planStart(provider, request, strategy)
                strategy == GoogleMultistopMode.NATIVE -> googlePlan.nativeStart(provider, request, viaStops, waypoints)
                else -> googlePlan.legsStart(provider, request, viaStops)
            }
        }
        return legacyStart(provider, request, destination, waypoints)
    }

    /** Start path for navigators without a Google Maps route plan: one provider start with waypoints. */
    private suspend fun legacyStart(
        provider: NavigationProvider,
        request: RouteLaunchRequest,
        destination: String,
        waypoints: List<String>,
    ): RouteLaunchOutcome {
        val autoGoSupported = provider.id == RouteNavigatorUris.YANDEX
        val approximate = isApproximateStart(request)
        val outcome = launchWithSplit(go = request.autoGo, autoGoSupported = autoGoSupported) {
            when (val result = provider.execute(NavigationCommand.Start(destination = destination, waypoints = waypoints))) {
                is NavigationResult.Ok -> startedOutcome(provider, request.destination, approximate = approximate)
                is NavigationResult.Degraded -> degradedStart(provider, request.destination, result, approximate)
                is NavigationResult.Unsupported -> RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
                is NavigationResult.Failed -> launchFailure(result.reason)
            }
        }
        val isUnknown = (outcome as? RouteLaunchOutcome.Failure)?.reason == RouteLaunchFailure.OUTCOME_UNKNOWN
        if (outcome !is RouteLaunchOutcome.Started && !isUnknown) return outcome
        val deadlineMs = request.postLaunchDeadlineMs
        commitTrackedDestination(provider.id, request.destination, deadlineMs, request.contentOrigin)
        if (outcome !is RouteLaunchOutcome.Started) return outcome
        return outcome.copy(assessment = assessWithinBudget(request.destination, deadlineMs))
    }

    /**
     * True when the resolved [provider] is Google Maps, so the Google route-plan paths run
     * whatever the configured navigator is: an explicit `app="google maps"` with another
     * configured navigator still gets the `via`/`legs`/`native` planning instead of a legacy
     * launch that drops waypoints.
     */
    private fun isGooglePlanNavigator(provider: NavigationProvider): Boolean =
        provider.id == GoogleMapsNavigationProvider.ID

    /**
     * Runs one route-start attempt through [NavigateSplitFlow], the same split-aware flow the
     * automation navigate action uses: an active split is exited, the launch runs fullscreen
     * with one retry on a transient failure after a real exit, the navigator's route screen is
     * waited for through [buttonVisible] and its start button pressed through [buttonClick]
     * when requested, and the split pair is restored. [buttonTimeoutMs][NavigateSplitFlow.Config]
     * bounds the wait for that button: by default the Yandex Navigator Go button seams, or the
     * Google Maps Start button seams and the confirm budget for a `native` multi-stop preview.
     * The flow's wait clamping ([NavigateSplitFlow.Config.deadlineMs]) reads the [nowMs] seam so
     * deterministic tests keep a deterministic clock. A launch that returns
     * [RouteLaunchOutcome.Failure] keeps its typed failure. A sent route whose screen the
     * deadline cut short is [RouteLaunchFailure.OUTCOME_UNKNOWN] and stays tracked. A launched
     * route whose auto-go or split restore then fails clears any tracked route the launch
     * committed and becomes [RouteLaunchFailure.FAILED]; only the split restore failing keeps the
     * outcome with a warning for an added stop and when [isRestoreFailureWarningOnly].
     * Every launch ends the late Start presses of an earlier one and takes over or waits for its
     * split restore; a split start still under way at the deadline ends this launch as
     * [RouteLaunchFailure.TIMEOUT].
     */    @Suppress("TooGenericExceptionCaught") // a refused launch is reported typed; provider failures come as exceptions
    private suspend fun launchWithSplit(
        go: Boolean,
        autoGoSupported: Boolean,
        buttonVisible: () -> Boolean = autoGoButtonVisible,
        buttonClick: () -> Boolean = autoGoClick,
        cfg: NavigateSplitFlow.Config = NavigateSplitFlow.Config(),
        isGooglePreview: Boolean = false,
        launch: suspend () -> RouteLaunchOutcome,
    ): RouteLaunchOutcome {
        lateStart.cancel()
        val deadlineMs = cfg.deadlineMs ?: currentCoroutineContext()[LaunchBound]?.deadlineMs
        var launched: RouteLaunchOutcome? = null
        val flow = NavigateSplitFlow(object : NavigateSplitFlow.Env {
            override fun activeSplitPair(): SplitPair? = splitActivePair()

            override suspend fun exitSplit(): Boolean = splitExit()

            override suspend fun restoreSplit(pair: SplitPair): String? =
                if (splitRestore(pair)) null else "split screen was not restored"

            override suspend fun sendIntent(): DispatchResult = try {
                val outcome = if (markSent()) launch() else RouteLaunchOutcome.Failure(RouteLaunchFailure.TIMEOUT)
                launched = outcome
                when (outcome) {
                    is RouteLaunchOutcome.Failure -> DispatchResult(
                        success = false,
                        reason = outcome.reason.name,
                        errorCode = if (outcome.reason.isTransient()) "failed" else null,
                    )
                    else -> DispatchResult(true)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "route launch failed: ${error.javaClass.simpleName}")
                launched = RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
                DispatchResult(success = false, reason = RouteLaunchFailure.FAILED.name, errorCode = "failed")
            }

            override fun a11yConnected(): Boolean = autoGoAccessibilityConnected()

            override fun goButtonVisible(): Boolean = buttonVisible()

            override fun clickGo(): Boolean = buttonClick()

            override suspend fun wait(ms: Long) = routeLaunchWait(ms)

            override fun nowMs(): Long = this@RouteStarter.nowMs()

            override fun log(line: String) {
                Log.i(TAG, line)
            }

            override fun text(id: Int, vararg args: Any): String =
                appStrings?.get(id, *args) ?: context.getString(id, *args)
        }, cfg.copy(deadlineMs = deadlineMs), splitRestorer)
        val result = flow.run(go = go, autoGoSupported = autoGoSupported)
        // A Google preview is judged by its guidance, and without a button an added stop stands.
        val isStanding = isGooglePreview || (launched is RouteLaunchOutcome.StopAdded && !autoGoSupported)
        return splitLaunchOutcome(launched, result, isStanding)
    }

    /**
     * What the launch that returned [launched] and the split-aware flow's [result] add up to.
     * [isStanding] launches survive a split screen that did not come back.
     */
    private fun splitLaunchOutcome(
        launched: RouteLaunchOutcome?,
        result: DispatchResult,
        isStanding: Boolean,
    ): RouteLaunchOutcome {
        if (result.errorCode == NavigateSplitFlow.ERROR_SPLIT_BUSY) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.TIMEOUT)
        }
        val outcome = launched ?: return RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
        if (outcome is RouteLaunchOutcome.Failure || result.success) return outcome
        Log.i(TAG, "route launch did not complete: ${result.reason}")
        if (result.errorCode == NavigateSplitFlow.ERROR_OUT_OF_TIME) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.OUTCOME_UNKNOWN)
        }
        if (result.errorCode == NavigateSplitFlow.ERROR_SPLIT_NOT_RESTORED && isStanding) {
            return outcome.withRestoreWarning()
        }
        // A failure outcome must not leave a route the launch already committed tracked.
        state.clear()
        return RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
    }

    private fun RouteLaunchOutcome.withRestoreWarning(): RouteLaunchOutcome = when (this) {
        is RouteLaunchOutcome.Started -> copy(warnings = warnings + SPLIT_NOT_RESTORED_WARNING)
        is RouteLaunchOutcome.StopAdded -> copy(warnings = warnings + SPLIT_NOT_RESTORED_WARNING)
        else -> this
    }
    /** Waits for a split restore of an earlier launch; false when it is still running at the deadline. */
    private suspend fun awaitPendingRestore(): Boolean {
        if (!splitRestorer.isRestoring) return true
        val deadlineMs = currentCoroutineContext()[LaunchBound]?.deadlineMs
        val waitMs = if (deadlineMs == null) PENDING_RESTORE_WAIT_MS else (deadlineMs - nowMs()).coerceAtLeast(0L)
        return timed("restore_wait") { splitRestorer.awaitIdle(waitMs) }
    }

    /** Records that the navigation app is about to be reached; false when this launch was given up. */
    private suspend fun markSent(): Boolean = currentCoroutineContext()[LaunchBound]?.markSent() ?: true

    /** Runs [block] and logs how long it took, also when it is cancelled. */
    private suspend fun <T> timed(step: String, block: suspend () -> T): T {
        val startedAtMs = nowMs()
        try {
            return block()
        } finally {
            Log.i(TAG, "navigate step: $step=${nowMs() - startedAtMs}ms")
        }
    }

    /** Failures a split exit can transiently provoke: worth one retry after the real exit. */
    private fun RouteLaunchFailure.isTransient(): Boolean =
        this == RouteLaunchFailure.LAUNCH_FAILED || this == RouteLaunchFailure.FAILED

    private fun degradedStart(
        provider: NavigationProvider,
        destination: RouteDestination,
        result: NavigationResult.Degraded,
        approximate: Boolean,
    ): RouteLaunchOutcome = if (provider.id == GoogleMapsNavigationProvider.ID) {
        // Google Maps started the route but dropped stops that did not fit its route link (INV-307).
        startedOutcome(provider, destination, droppedWaypointWarnings(result.reason), approximate)
    } else {
        // A legacy navigator opened its search screen: no route is running (INV-307 honesty).
        Log.i(TAG, "start degraded by ${provider.id}: ${result.reason}")
        RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
    }

    private fun startedOutcome(
        provider: NavigationProvider,
        destination: RouteDestination,
        warnings: List<String> = emptyList(),
        approximate: Boolean = false,
    ): RouteLaunchOutcome.Started {
        // Scheduled here, right after provider.execute, so the foreground window starts at the launch.
        checkForeground(provider.id)
        return RouteLaunchOutcome.Started(
            provider = providerName(provider.id),
            destination = destination.label,
            warnings = warnings,
            approximate = approximate,
        )
    }

    /**
     * `add_stop` on the tracked route: on a Google Maps plan the stop extends the plan without
     * relaunch while stops are pending and relaunches to the new stop when guidance already
     * heads to the final destination, using the tracked plan's recorded `strategy`; other
     * navigators re-issue the whole route. With active Google Maps guidance and no tracked
     * route the stop is refused with [RouteLaunchFailure.NEEDS_FINAL_DESTINATION] and nothing is
     * launched or committed. The whole plan read, update and launch decision runs under the
     * shared [RoutePlanLock].
     */
    private suspend fun addStop(request: RouteLaunchRequest): RouteLaunchOutcome {
        val queuedAtMs = nowMs()
        return planLock.mutex.withLock {
            Log.i(TAG, "navigate step: plan_lock=${nowMs() - queuedAtMs}ms")
            addStopLocked(request)
        }
    }

    private suspend fun addStopLocked(request: RouteLaunchRequest): RouteLaunchOutcome {
        val route = liveRoute()
        if (route == null) {
            return RouteLaunchOutcome.Failure(
                if (googlePlan.isGoogleGuidanceActive()) {
                    RouteLaunchFailure.NEEDS_FINAL_DESTINATION
                } else {
                    RouteLaunchFailure.NO_ACTIVE_ROUTE
                },
            )
        }
        val provider = providerFor(route.providerId)
        if (!provider.capabilities.canAddStop) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
        }
        if (googlePendingStopCount(route) >= MAX_STOPS) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
        }
        val stop = routingText(request.destination)
        if (stop.isEmpty()) return RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
        if (isGooglePlanNavigator(provider)) {
            return googlePlan.addGoogleStop(provider, route, request, route.strategy)
        }
        if (!awaitPendingRestore() || !markSent()) {
            return RouteLaunchOutcome.Failure(RouteLaunchFailure.TIMEOUT)
        }
        val result = provider.execute(
            NavigationCommand.AddStop(
                origin = null,
                destination = reissueDestination(route),
                waypoints = route.waypoints + stop,
            ),
        )
        return when (result) {
            is NavigationResult.Ok -> stopAdded(provider, request.destination, route.destination)
            is NavigationResult.Degraded -> {
                // Google re-issued the route without a stop that did not fit its link limit: not
                // added, but the provider already replaced the tracked route, so the running
                // route keeps its human destination label.
                restoreTrackedDestinationLabel(provider.id, route.destination)
                RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
            }
            is NavigationResult.Unsupported -> RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
            is NavigationResult.Failed -> launchFailure(result.reason)
        }
    }

    /**
     * Destination text for re-issuing the tracked route: its coordinates when known, because the
     * tracked destination itself is the human label after a start; the routing query otherwise.
     */
    private fun reissueDestination(route: NavigationStateStore.Route): String {
        val lat = route.destinationLat
        val lon = route.destinationLon
        return if (lat != null && lon != null) formatCoordinates(lat, lon) else route.destinationQuery
    }

    private fun stopAdded(
        provider: NavigationProvider,
        stop: RouteDestination,
        routeLabel: String,
    ): RouteLaunchOutcome {
        restoreTrackedDestinationLabel(provider.id, routeLabel)
        checkForeground(provider.id)
        return RouteLaunchOutcome.StopAdded(provider = providerName(provider.id), destination = stop.label)
    }

    /**
     * Commits the human destination label and coordinates to the tracked route after a
     * successful start. The provider stored its routing text (`lat,lon` or the query); the label
     * is written first, before any suspension, so the route store does not keep that routing
     * text as the displayed destination across a geocode wait, while the text itself moves to
     * [NavigationStateStore.Route.routingQuery] for any later re-geocode, and the coordinates
     * follow from the resolved [destination] itself or from re-geocoding a text destination
     * through [GeocodeChain]. Coordinates the provider already stored stay when no anchor is
     * known. Only an anchor at house or street precision is written (D3.5): an imprecise
     * re-geocode leaves the coordinates unknown, so the arrival gate is never armed from a
     * town-level point. [deadlineMs], when set, bounds the re-geocode to the remaining
     * post-launch budget.
     */
    private suspend fun commitTrackedDestination(
        providerId: String,
        destination: RouteDestination,
        deadlineMs: Long? = null,
        contentOrigin: ContentOrigin = ContentOrigin.CAR,
    ) {
        val human = destination.label.trim()
        if (human.isEmpty()) return
        val tracked = state.current() ?: return
        if (tracked.providerId != providerId) return
        relabelTracked(tracked, human, contentOrigin)
        if (tracked.destinationLat != null && tracked.destinationLon != null) return
        val anchor = destinationAnchor(destination, deadlineMs) ?: return
        if (!anchor.isPreciseAnchor()) return
        val latest = state.current() ?: return
        if (latest.providerId != providerId || latest.destination != human) return
        if (latest.destinationLat != null && latest.destinationLon != null) return
        state.set(latest.copy(destinationLat = anchor.lat, destinationLon = anchor.lon))
    }

    private fun relabelTracked(tracked: NavigationStateStore.Route, human: String, contentOrigin: ContentOrigin) {
        val mergedOrigin = tracked.origin.merge(contentOrigin)
        if (tracked.destination != human || tracked.origin != mergedOrigin) {
            state.set(tracked.relabeled(human, mergedOrigin))
        }
    }

    /**
     * Anchor of [destination]: the resolved point for coordinates and `lat,lon` text as is,
     * both stamped [RESOLVED_COORD_PRECISION], and any other text through the geocode chain
     * (Google Places text search, then the Android Geocoder), never the city-level weather
     * geocoder; the geocode result keeps its backend precision so the commit gates can reject
     * a town-level match (D3.5).
     */
    private suspend fun destinationAnchor(
        destination: RouteDestination,
        deadlineMs: Long?,
    ): RouteAnchor? = when (destination) {
        is RouteDestination.Coordinates -> RouteAnchor(
            destination.lat,
            destination.lon,
            precision = RESOLVED_COORD_PRECISION,
        )
        is RouteDestination.Text -> {
            val parsed = parseRouteCoordinates(destination.query)
            if (parsed != null) {
                RouteAnchor(parsed.first, parsed.second, precision = RESOLVED_COORD_PRECISION)
            } else {
                resolveTextAnchor(destination.query, deadlineMs)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // a failed re-geocode leaves the coordinates unknown
    private suspend fun resolveTextAnchor(query: String, deadlineMs: Long?): RouteAnchor? {
        val budgetMs = postLaunchBudgetMs(deadlineMs, DESTINATION_ANCHOR_TIMEOUT_MS)
        if (budgetMs <= 0L) return null
        return try {
            timed("anchor") { withTimeoutOrNull(budgetMs) { geocode.anchor(query) } }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "destination re-geocode failed: ${error.javaClass.simpleName}")
            null
        }
    }

    /**
     * Time left for post-launch enrichment: [fallbackMs] when no [deadlineMs] is set, otherwise
     * the remaining time up to [deadlineMs] capped at [fallbackMs] (never negative).
     */
    private fun postLaunchBudgetMs(deadlineMs: Long?, fallbackMs: Long): Long =
        if (deadlineMs == null) fallbackMs else (deadlineMs - nowMs()).coerceIn(0L, fallbackMs)

    /**
     * Restores the human destination label after `add_stop` re-issued the route through the
     * provider; the stored coordinates stay as they are, so `add_stop` re-issues by coordinates
     * while `route_status` and the route-ended event name the place (Appendix A/B).
     */
    private fun restoreTrackedDestinationLabel(providerId: String, label: String) {
        val human = label.trim()
        if (human.isEmpty()) return
        val tracked = state.current() ?: return
        if (tracked.providerId != providerId || tracked.destination == human) return
        state.set(tracked.relabeled(human, tracked.origin))
    }

    /** [human] as the displayed destination; the text the route was issued with moves to the routing query. */
    private fun NavigationStateStore.Route.relabeled(
        human: String,
        contentOrigin: ContentOrigin = origin,
    ): NavigationStateStore.Route =
        copy(
            destination = human,
            routingQuery = routingQuery ?: destination,
            origin = origin.merge(contentOrigin),
        )

    /**
     * The tracked route for `add_stop`: the app-started route as the status readers see it
     * ([liveForRouteRead]), so another navigator's guidance in the hub never hides it. The
     * reissue path uses the stored coordinates or destination text, not hub guidance.
     */
    private fun liveRoute(): NavigationStateStore.Route? =
        state.current().liveForRouteRead(NavGuidanceHub.activeFamily())

    private suspend fun preview(request: RouteLaunchRequest): RouteLaunchOutcome {
        val provider = resolveProvider(request.app)
            ?: return RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED)
        val uri = previewUri(provider.id, request.destination)
            ?: return RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
        return launchWithSplit(go = false, autoGoSupported = false) {
            val failure = if (provider.id == GoogleMapsNavigationProvider.ID) {
                launchGoogleUri(uri)
            } else {
                launchLegacyUri(uri)
            }
            if (failure != null) {
                failure
            } else {
                checkForeground(provider.id)
                RouteLaunchOutcome.PreviewShown(
                    provider = providerName(provider.id),
                    destination = request.destination.label,
                )
            }
        }
    }

    private fun previewUri(providerId: String, destination: RouteDestination): String? = when (destination) {
        is RouteDestination.Coordinates -> coordinatesPreviewUri(providerId, destination)
        is RouteDestination.Text -> textPreviewUri(providerId, destination.query.trim())
    }

    private fun coordinatesPreviewUri(providerId: String, destination: RouteDestination.Coordinates): String =
        when (providerId) {
            GoogleMapsNavigationProvider.ID -> GoogleMapsUris.showPoint(destination.lat, destination.lon)
            RouteNavigatorUris.MAPS -> RouteNavigatorUris.mapsShowPoint(destination.lat, destination.lon)
            else -> RouteNavigatorUris.showPoint(
                navigator = providerId,
                lat = destination.lat,
                lon = destination.lon,
                label = destination.label.takeIf { it.isNotBlank() },
            )
        }

    private fun textPreviewUri(providerId: String, query: String): String? {
        if (query.isEmpty()) return null
        return when (providerId) {
            GoogleMapsNavigationProvider.ID -> GoogleMapsUris.search(query)
            RouteNavigatorUris.MAPS -> RouteNavigatorUris.mapsSearch(query)
            else -> RouteNavigatorUris.search(providerId, query)
        }
    }

    private fun launchGoogleUri(uri: String): RouteLaunchOutcome.Failure? {
        val candidates = googlePackages.installedPackages()
        if (candidates.isEmpty()) return RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED)
        if (candidates.any { packageName -> launcher.launch(uri, packageName) }) return null
        return RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
    }

    private fun launchLegacyUri(uri: String): RouteLaunchOutcome.Failure? =
        if (launcher.launch(uri, null)) null else RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED)

    /** The provider for this launch: the configured one, or the installed app the driver named. */
    private suspend fun resolveProvider(app: String?): NavigationProvider? {
        val named = app?.trim()?.takeIf { it.isNotEmpty() } ?: return resolver.resolve()
        val packageName = matchInstalledApp(named) ?: return null
        return providerForPackage(packageName)
    }

    private suspend fun matchInstalledApp(name: String): String? {
        val apps = navigatorApps.installedApps()
        if (apps.isEmpty()) return null
        val needle = name.lowercase(Locale.ROOT)
        apps.firstOrNull { it.packageName.equals(name, ignoreCase = true) }?.let { return it.packageName }
        val aliases = APP_ALIASES[needle] ?: APP_ALIASES[needle.replace('_', ' ')]
        if (aliases != null) apps.firstOrNull { it.packageName in aliases }?.let { return it.packageName }
        return apps.firstOrNull { it.label.trim().lowercase(Locale.ROOT) == needle }?.packageName
            ?: apps.firstOrNull { it.label.lowercase(Locale.ROOT).contains(needle) }?.packageName
    }

    private fun providerForPackage(packageName: String): NavigationProvider? = when {
        packageName in NavPackages.GOOGLE_MAPS -> googleMaps
        packageName in NavPackages.YANDEX_NAVI -> providerFor(RouteNavigatorUris.YANDEX)
        packageName in NavPackages.YANDEX_MAPS -> providerFor(RouteNavigatorUris.MAPS)
        packageName == RouteNavigatorUris.DGIS_PACKAGE -> providerFor(RouteNavigatorUris.DGIS)
        packageName == RouteNavigatorUris.WAZE_PACKAGE -> providerFor(RouteNavigatorUris.WAZE)
        else -> null
    }

    private fun providerFor(providerId: String): NavigationProvider =
        if (providerId == GoogleMapsNavigationProvider.ID) {
            googleMaps
        } else {
            LegacyNavigationProvider(launcher, providerId, state)
        }

    /**
     * Model-facing navigator id: the ids `NavigationProvider.id` documents (`google_maps`,
     * `yandex_navi`, `yandex_maps`, `2gis`, `waze`), as the Appendix A `navigate` result shows.
     */
    private fun providerName(providerId: String): String = when (providerId) {
        GoogleMapsNavigationProvider.ID -> NAVIGATOR_GOOGLE_MAPS
        RouteNavigatorUris.YANDEX -> NAVIGATOR_YANDEX_NAVI
        RouteNavigatorUris.MAPS -> NAVIGATOR_YANDEX_MAPS
        RouteNavigatorUris.DGIS -> NAVIGATOR_2GIS
        RouteNavigatorUris.WAZE -> RouteNavigatorUris.WAZE
        else -> providerId
    }

    @Suppress("TooGenericExceptionCaught") // a failing estimate leaves the assessment empty; the launch result stands
    private suspend fun assessWithinBudget(destination: RouteDestination, deadlineMs: Long?): RouteAssessment {
        // A text-only destination has no located target, so no estimate can be computed for it.
        if (destination !is RouteDestination.Coordinates) return RouteAssessment()
        val budgetMs = postLaunchBudgetMs(deadlineMs, ASSESSMENT_BUDGET_MS)
        if (budgetMs <= 0L) return RouteAssessment()
        return try {
            timed("assess") { withTimeoutOrNull(budgetMs) { estimateAssessment(destination) } } ?: RouteAssessment()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "route assessment failed: ${error.javaClass.simpleName}")
            RouteAssessment()
        }
    }

    private suspend fun estimateAssessment(destination: RouteDestination): RouteAssessment =
        when (val outcome = travelTime.estimate(TravelTimeRequest(destination))) {
            is TravelTimeOutcome.Estimate -> RouteAssessment(
                etaMin = outcome.estimate.minutes,
                arrivalBatteryPct = outcome.estimate.arrivalBatteryPct,
                rangeOk = outcome.estimate.rangeOk,
            )
            is TravelTimeOutcome.Failure -> RouteAssessment()
        }

    /** Schedules the non-blocking foreground check for the navigator behind [providerId]. */
    private fun checkForeground(providerId: String) {
        val packages = foregroundPackages(providerId)
        if (packages.isEmpty()) return
        val sinceMs = nowMs() - FOREGROUND_SLACK_MS
        scope.launch { awaitForeground(packages, sinceMs) }
    }

    private suspend fun awaitForeground(packages: Set<String>, sinceMs: Long) {
        var remainingMs = FOREGROUND_WAIT_MS
        while (true) {
            if (isInForeground(packages, sinceMs)) return
            if (remainingMs <= 0L) break
            delay(FOREGROUND_POLL_MS)
            remainingMs -= FOREGROUND_POLL_MS
        }
        events.emitSafely(ConversationEvent.of(ConversationEvents.navigatorNotForeground, atMs = nowMs()))
    }

    @Suppress("TooGenericExceptionCaught") // a failing probe proves nothing: keep polling, then emit the event
    private fun isInForeground(packages: Set<String>, sinceMs: Long): Boolean = try {
        foregroundPackagesSince(sinceMs).any { it in packages }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "foreground probe failed: ${error.javaClass.simpleName}")
        false
    }

    private fun foregroundPackages(providerId: String): Set<String> = when (providerId) {
        GoogleMapsNavigationProvider.ID -> NavPackages.GOOGLE_MAPS
        RouteNavigatorUris.YANDEX -> NavPackages.YANDEX_NAVI
        RouteNavigatorUris.MAPS -> NavPackages.YANDEX_MAPS
        RouteNavigatorUris.DGIS -> setOf(RouteNavigatorUris.DGIS_PACKAGE)
        RouteNavigatorUris.WAZE -> setOf(RouteNavigatorUris.WAZE_PACKAGE)
        else -> emptySet()
    }

    /**
     * Port of the v1 foreground proof: the package resumed in the usage events since [sinceMs]
     * plus the package of the live accessibility window. Android 12 blocks background activity
     * starts silently, so a non-throwing `startActivity` alone is not proof that the app surfaced.
     */
    @Suppress("TooGenericExceptionCaught") // a missing service or window proves no package surfaced
    private fun probeForeground(sinceMs: Long): List<String> {
        val viaEvents = try {
            val usageStats = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            if (usageStats == null) null else CameraStateMonitor.latestResumed(usageStats, sinceMs, nowMs() + 1)?.first
        } catch (error: Exception) {
            Log.w(TAG, "usage stats probe failed: ${error.javaClass.simpleName}")
            null
        }
        val viaWindow = try {
            SteeringWheelKeyService.instance?.rootInActiveWindow?.packageName?.toString()
        } catch (error: Exception) {
            Log.w(TAG, "accessibility window probe failed: ${error.javaClass.simpleName}")
            null
        }
        return listOfNotNull(viaEvents, viaWindow)
    }

    @Suppress("TooGenericExceptionCaught") // a refused activity start reports the shortcut as not launched
    private fun startShortcutIntent(action: String, packageName: String): Boolean = try {
        val intent = Intent(action).setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (error: Exception) {
        Log.w(TAG, "shortcut intent failed: ${error.javaClass.simpleName}")
        false
    }

    /** Runs [block] on the present Navigator accessibility root and recycles it. */
    private fun withNavigatorRoot(
        block: (AccessibilityNodeInfo?) -> Boolean,
    ): Boolean {
        val root = SteeringWheelKeyService.instance?.findNavigatorRoot() ?: return false
        return try {
            block(root)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    /**
     * Runs [block] on the roots of every Google Maps window on any display, so Maps is found in a
     * split pane while another app is in front, and recycles them; empty when it has none.
     */
    private fun <T> withGoogleMapsRoots(block: (List<AccessibilityNodeInfo>) -> T): T {
        val service = SteeringWheelKeyService.instance ?: return block(emptyList())
        val roots = service.navigatorWindowRoots()?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(service.findNavigatorRoot())
        return try {
            block(roots.filter { it.packageName?.toString() in NavPackages.GOOGLE_MAPS })
        } finally {
            @Suppress("DEPRECATION")
            roots.forEach { root -> runCatching { root.recycle() } }
        }
    }

    private companion object {
        const val TAG = "RouteStarter"

        /** Log placeholder for a slot without a stored coordinate precision (D3.6). */
        const val NONE_PRECISION = "none"

        /** Stops after which `add_stop` is refused; matches the `via` limit of the tool schema. */
        const val MAX_STOPS = 5

        /** How long after a launch the navigator has to reach the foreground before the event fires. */
        const val FOREGROUND_WAIT_MS = 6_000L
        const val FOREGROUND_POLL_MS = 150L

        /** Launch timestamps may lag the foreground proof slightly; the v1 window started 1 s back. */
        const val FOREGROUND_SLACK_MS = 1_000L

        /**
         * Budget for re-geocoding a text destination after the route already started: a slow
         * geocode leaves the tracked destination's coordinates unknown instead of delaying the
         * launch result.
         */
        const val DESTINATION_ANCHOR_TIMEOUT_MS = 2_000L

        /**
         * Budget for the post-launch detour/range assessment: a slow estimate omits the range
         * fields instead of making the tool time out after the route has already started.
         */
        const val ASSESSMENT_BUDGET_MS = 2_000L

        /** Lets steps bounded by the deadline itself finish and report before the launch is given up. */
        const val DEADLINE_GRACE_MS = 300L

        /** Longest wait of a launch without a deadline for an earlier split restore. */
        const val PENDING_RESTORE_WAIT_MS = 10_000L

        /** Warning of an added stop whose split screen did not come back. */
        const val SPLIT_NOT_RESTORED_WARNING = "split screen was not restored"

        // Model-facing navigator ids (NavigationProvider.id documentation; Appendix A `provider`).
        const val NAVIGATOR_GOOGLE_MAPS = "google_maps"
        const val NAVIGATOR_YANDEX_NAVI = "yandex_navi"
        const val NAVIGATOR_YANDEX_MAPS = "yandex_maps"
        const val NAVIGATOR_2GIS = "2gis"

        // Spoken names of the navigation apps, mapped to candidate packages in preference order.
        // The Russian names are written as unicode escapes for the no-Cyrillic source rule; they
        // are input keywords, never UI copy.
        val APP_ALIASES: Map<String, List<String>> = mapOf(
            "google" to NavPackages.GOOGLE_MAPS_ORDERED,
            "google maps" to NavPackages.GOOGLE_MAPS_ORDERED,
            "gmaps" to NavPackages.GOOGLE_MAPS_ORDERED,
            "waze" to listOf(RouteNavigatorUris.WAZE_PACKAGE),
            "yandex" to listOf(RouteNavigatorUris.YANDEX_PACKAGE),
            "yandex navigator" to listOf(RouteNavigatorUris.YANDEX_PACKAGE),
            "yandex navi" to listOf(RouteNavigatorUris.YANDEX_PACKAGE),
            "yandex maps" to NavPackages.YANDEX_MAPS.toList(),
            "2gis" to listOf(RouteNavigatorUris.DGIS_PACKAGE),
            "2 gis" to listOf(RouteNavigatorUris.DGIS_PACKAGE),
            "dgis" to listOf(RouteNavigatorUris.DGIS_PACKAGE),
            // ru: "yandex navigator"
            "\u044f\u043d\u0434\u0435\u043a\u0441 \u043d\u0430\u0432\u0438\u0433\u0430\u0442\u043e\u0440" to
                listOf(RouteNavigatorUris.YANDEX_PACKAGE),
            // ru: "navigator"
            "\u043d\u0430\u0432\u0438\u0433\u0430\u0442\u043e\u0440" to listOf(RouteNavigatorUris.YANDEX_PACKAGE),
            // ru: "yandex maps"
            "\u044f\u043d\u0434\u0435\u043a\u0441 \u043a\u0430\u0440\u0442\u044b" to NavPackages.YANDEX_MAPS.toList(),
            // ru: "2gis"
            "2\u0433\u0438\u0441" to listOf(RouteNavigatorUris.DGIS_PACKAGE),
        )
    }
}

/**
 * Carried by one launch: its [deadlineMs], null without one, and whether anything has reached
 * the navigation app, so a launch given up can never send late.
 */
private class LaunchBound(val deadlineMs: Long?) : AbstractCoroutineContextElement(Key) {
    private var isSent = false
    private var isClosed = false

    /** False when the launch was given up and must not send. */
    @Synchronized
    fun markSent(): Boolean {
        if (isClosed) return false
        isSent = true
        return true
    }

    /** Gives the launch up when nothing was sent; false when something already was. */
    @Synchronized
    fun closeUnsent(): Boolean {
        if (isSent) return false
        isClosed = true
        return true
    }

    /** Refuses every further send of a cancelled launch; true when nothing was sent. */
    @Synchronized
    fun cancelSends(): Boolean {
        isClosed = true
        return !isSent
    }
    companion object Key : CoroutineContext.Key<LaunchBound>
}

/**
 * The tracked route when it is live for [hubFamily]: with a non-blank destination and compatible
 * with the guidance family the hub holds whenever it holds one. There is no age cut here: the
 * end watcher owns the four-hour ceiling ([NavigationStateStore.MAX_ROUTE_AGE_MS]) and keeps a
 * moving car's route, so a reader must not hide it earlier.
 * Family-filtered base of [liveForRouteRead], which `add_stop` and the status/context readers use
 * so another navigator's hub guidance never hides an app-started route.
 */
internal fun NavigationStateStore.Route?.liveForGuidance(
    hubFamily: NavGuidanceHub.GuidanceFamily?,
): NavigationStateStore.Route? {
    val route = this ?: return null
    if (route.destination.isBlank()) return null
    if (hubFamily != null && route.guidanceFamily() != hubFamily) return null
    return route
}

/**
 * The stored route as the status and context readers see it: live for [hubFamily] when it
 * matches, otherwise live on its own (destination only). A route the app started must
 * stay visible to `route_status` and `<context route>` even while the hub's guidance family
 * names another navigator, so the family filter never hides it; callers must then ignore the
 * other family's hub guidance.
 */
internal fun NavigationStateStore.Route?.liveForRouteRead(
    hubFamily: NavGuidanceHub.GuidanceFamily?,
): NavigationStateStore.Route? = liveForGuidance(hubFamily) ?: liveForGuidance(hubFamily = null)

/**
 * Sink for navigation events the assistant queues for the next turn (Section 4.13, Appendix B):
 * `navigator did not come to the foreground` and `route to <destination> ended: …`.
 *
 * The P3 integration round points it at the engine's event queue (`recordSurfaceEvent`);
 * [None] is for tests and standalone construction only, because a production sink that drops
 * events would hide the foreground and route-end events from the model.
 */
fun interface NavigationEventSink {
    fun emit(event: ConversationEvent)

    companion object {
        /** Sink that drops every event; for tests only - never the production wiring. */
        val None: NavigationEventSink = NavigationEventSink { }
    }
}

/** The Home/Work places used by the offline "navigate home/work" path (Section 4.17). */
enum class HomeWorkSlot(
    /** Slot label in [MemoryPort] and the Waze favorite shortcut name. */
    val key: String,
    /** Model-facing title of the slot. */
    val display: String,
) {
    HOME("home", "Home"),
    WORK("work", "Work"),
}

/** Emits [event] to this sink; a failing sink is logged and never breaks the navigation flow. */
@Suppress("TooGenericExceptionCaught") // an event sink failure must not break navigation
internal fun NavigationEventSink.emitSafely(event: ConversationEvent) {
    try {
        emit(event)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(EVENT_TAG, "navigation event emit failed: ${error.javaClass.simpleName}")
    }
}

private const val EVENT_TAG = "NavigationEventSink"
