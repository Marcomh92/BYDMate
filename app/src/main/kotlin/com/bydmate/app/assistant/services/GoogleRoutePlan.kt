package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.agent.nav.GoogleMapsUris
import com.bydmate.app.agent.nav.NavigationCommand
import com.bydmate.app.agent.nav.NavigationProvider
import com.bydmate.app.agent.nav.NavigationResult
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.parseRouteCoordinates
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.agent.poi.RouteAnchor
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.ports.RouteAssessment
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.data.automation.GoogleMultistopMode
import com.bydmate.app.data.automation.NavigateSplitFlow
import com.bydmate.app.data.automation.PlaceGeometry
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.guidanceSeenSince
import com.bydmate.app.navdata.hasGuidanceOf
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * Google Maps multi-stop route planning for [RouteStarter]: the `legs` and `native` start
 * paths (D2.3, D2.4), the Google `add_stop` paths (D2.3/D2.6) and the Start-button
 * confirmation window of a `native` preview.
 *
 * [RouteStarter] keeps the navigator selection, the shared split-aware launch flow, the
 * foreground check and the destination anchor; this collaborator owns only what differs for
 * Google Maps plans, and [GooglePlanCommit] owns the plan records written into
 * [NavigationStateStore], so the starter stays a single dispatcher over its helpers (PAT-009).
 */
@Suppress("TooManyFunctions") // one small step per function of the two multi-stop strategies
internal class GoogleRoutePlan(
    private val state: NavigationStateStore,
    private val nowMs: () -> Long,
    private val host: GoogleRoutePlanHost,
    private val lateStart: GoogleStartPresser,
) {

    private val plans = GooglePlanCommit(state, nowMs, host)

    /**
     * True when the hub reports Google Maps guidance or route facts, even without a tracked
     * route (D2.6). Notification-only route facts (no active guidance) count as well.
     */
    fun isGoogleGuidanceActive(): Boolean {
        val hub = NavGuidanceHub.snapshot(nowMs())
        return hub.hasGuidanceOf(NavGuidanceHub.GuidanceFamily.GOOGLE, NavGuidanceHub.activeFamily())
    }

    /** True when [route] already carries [stop], matched as `add_stop` matches duplicates. */
    fun isPlanned(route: NavigationStateStore.Route, stop: RouteDestination): Boolean =
        plans.plannedStopMatch(route, plans.targetOf(stop)) != null

    /**
     * Google Maps single-destination start: the documented auto-start link, unchanged in both
     * strategies, plus the route plan (current target = the final destination) so `add_stop`
     * and `route_status` know what guidance is doing.
     */
    suspend fun planStart(
        provider: NavigationProvider,
        request: RouteLaunchRequest,
        strategy: GoogleMultistopMode,
    ): RouteLaunchOutcome {
        val destination = request.destination
        val routing = routingText(destination)
        val approximate = isApproximateStart(request)
        val outcome = host.splitLaunch(go = request.autoGo) {
            when (val result = provider.execute(NavigationCommand.Start(destination = routing, waypoints = emptyList()))) {
                is NavigationResult.Ok -> host.started(provider, destination, emptyList(), approximate)
                is NavigationResult.Degraded -> host.started(
                    provider, destination, droppedWaypointWarnings(result.reason), approximate,
                )
                is NavigationResult.Unsupported -> RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
                is NavigationResult.Failed -> launchFailure(result.reason)
            }
        }
        if (outcome !is RouteLaunchOutcome.Started) return outcome
        val deadlineMs = request.postLaunchDeadlineMs
        val stops = GooglePlanCommit.StopPlan(plans.targetOf(destination), emptyList(), strategy)
        plans.commitPlan(
            plans.planCommit(
                provider.id, destination, stops,
                startedAtMs = plans.launchedAtMs(provider.id, routing),
                sourceRef = request.sourceRef,
                contentOrigin = request.contentOrigin,
            ),
            deadlineMs,
        )
        return outcome.copy(assessment = host.assess(destination, deadlineMs))
    }

    /**
     * Google Maps `legs` multi-stop start: launches single-destination guidance to the first
     * `via` stop, records the full plan (`currentTarget` = first stop, `remainingStops` = the
     * other stops ending with the final destination) and reports `mode = "legs"` with
     * `guidingTo` = the first stop's label. Guidance starts at the first stop only; no route
     * link carries both waypoints and `dir_action`.
     */
    suspend fun legsStart(
        provider: NavigationProvider,
        request: RouteLaunchRequest,
        viaStops: List<RouteDestination>,
    ): RouteLaunchOutcome {
        val destination = request.destination
        val firstTarget = plans.targetOf(viaStops.first())
        val finalTarget = plans.targetOf(destination)
        val remaining = viaStops.drop(1).map(plans::targetOf) + finalTarget
        val approximate = isApproximateStart(request)
        val outcome = host.splitLaunch(go = request.autoGo) {
            when (val result = provider.execute(
                NavigationCommand.Start(destination = firstTarget.routingText, waypoints = emptyList()),
            )) {
                is NavigationResult.Ok -> host.started(provider, destination, emptyList(), approximate).copy(
                    mode = GoogleMultistopMode.LEGS.wire,
                    guidingTo = firstTarget.label,
                    relaunched = false,
                )
                is NavigationResult.Degraded -> host.started(
                    provider, destination, droppedWaypointWarnings(result.reason), approximate,
                ).copy(
                    mode = GoogleMultistopMode.LEGS.wire,
                    guidingTo = firstTarget.label,
                    relaunched = false,
                )
                is NavigationResult.Unsupported -> RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
                is NavigationResult.Failed -> launchFailure(result.reason)
            }
        }
        if (outcome !is RouteLaunchOutcome.Started) return outcome
        val deadlineMs = request.postLaunchDeadlineMs
        val stops = GooglePlanCommit.StopPlan(firstTarget, remaining, GoogleMultistopMode.LEGS)
        plans.commitPlan(
            plans.planCommit(
                provider.id, destination, stops,
                startedAtMs = plans.launchedAtMs(provider.id, firstTarget.routingText),
                sourceRef = request.sourceRef,
                contentOrigin = request.contentOrigin,
            ),
            deadlineMs,
        )
        return outcome.copy(assessment = host.assess(destination, deadlineMs))
    }

    /**
     * Google Maps `native` multi-stop start: opens the directions preview with every stop and
     * presses Google Maps' Start button. A confirmed guidance returns
     * [RouteLaunchOutcome.Started] with `mode = "native"` and the plan recorded; a missed press
     * or unconfirmed start returns [RouteLaunchOutcome.PreviewShown] with the plan recorded and
     * a preview deadline, never a failure, and leaves [GoogleStartPresser] pressing Start. A
     * launch that never showed the preview (not installed, refused, URL too long) keeps its typed
     * [RouteLaunchOutcome.Failure] and writes no plan.
     */
    suspend fun nativeStart(
        provider: NavigationProvider,
        request: RouteLaunchRequest,
        viaStops: List<RouteDestination>,
        waypoints: List<String>,
    ): RouteLaunchOutcome {
        val destination = request.destination
        val firstTarget = plans.targetOf(viaStops.first())
        val remaining = viaStops.drop(1).map(plans::targetOf) + plans.targetOf(destination)
        val deadlineMs = request.postLaunchDeadlineMs
        val approximate = isApproximateStart(request)
        val basePlan = plans.planCommit(
            provider.id,
            destination,
            GooglePlanCommit.StopPlan(firstTarget, remaining, GoogleMultistopMode.NATIVE),
            startedAtMs = 0L,
            sourceRef = request.sourceRef,
            contentOrigin = request.contentOrigin,
        )
        val preview = launchNativePreview(
            destinationRouting = routingText(destination),
            waypoints = waypoints,
            deadlineMs = deadlineMs,
        ) { dropped ->
            host.started(
                provider = provider,
                destination = destination,
                warnings = droppedWaypointWarnings("$DROPPED_WAYPOINTS_PREFIX$dropped"),
                approximate = approximate,
            ).copy(
                mode = GoogleMultistopMode.NATIVE.wire,
                guidingTo = firstTarget.label,
                relaunched = false,
            )
        }
        return when (preview) {
            is NativePreview.Failed -> preview.outcome
            is NativePreview.Confirmed -> {
                plans.commitPlan(basePlan.copy(startedAtMs = preview.startedAtMs), deadlineMs)
                (preview.outcome as RouteLaunchOutcome.Started).copy(
                    assessment = host.assess(destination, deadlineMs),
                )
            }
            is NativePreview.Shown -> {
                plans.commitPlan(
                    basePlan.copy(
                        startedAtMs = preview.startedAtMs,
                        previewDeadlineMs = nowMs() + AssistantBudgets.PREVIEW_CONFIRM_WINDOW_MS,
                    ),
                    deadlineMs,
                )
                lateStart.watch(preview.lateStart)
                RouteLaunchOutcome.PreviewShown(
                    provider = GOOGLE_MAPS_PROVIDER_NAME,
                    destination = destination.label,
                    stopCount = preview.stopCount,
                    mode = GoogleMultistopMode.NATIVE.wire,
                )
            }
        }
    }

    /**
     * `add_stop` on a Google Maps route plan, in either strategy: a stop the plan already
     * carries (its current target, a remaining stop or the final destination, matched by
     * [GooglePlanCommit.plannedStopMatch]) is reported with the `already on the route` warning
     * and changes nothing. Otherwise `legs` appends to the pending stops without a relaunch
     * while stops are pending and relaunches to the new stop when heading to the final
     * destination; `native` re-opens the directions preview with the stop included.
     */
    suspend fun addGoogleStop(
        provider: NavigationProvider,
        route: NavigationStateStore.Route,
        request: RouteLaunchRequest,
        strategy: GoogleMultistopMode,
    ): RouteLaunchOutcome {
        val stopTarget = plans.targetOf(request.destination)
        val matched = plans.plannedStopMatch(route, stopTarget)
        if (matched != null) {
            return RouteLaunchOutcome.StopAdded(
                provider = GOOGLE_MAPS_PROVIDER_NAME,
                destination = request.destination.label,
                warnings = listOf(DUPLICATE_STOP_WARNING),
                mode = strategy.wire,
                guidingTo = route.currentTarget?.label ?: matched.label,
                relaunched = false,
            )
        }
        val pending = plans.pendingTargets(route)
        return when {
            strategy == GoogleMultistopMode.NATIVE ->
                nativeAddStop(provider, route, request, stopTarget, pending)
            pending.isNotEmpty() -> appendGoogleStop(route, request, stopTarget, pending)
            else -> relaunchGoogleStop(provider, route, request, stopTarget)
        }
    }

    /** Result of a `native` preview launch and its Start press. */
    private sealed interface NativePreview {
        /**
         * A preview that was never shown: not installed, refused, URL too long or no launch flow.
         * The caller propagates [outcome] and records no plan.
         */
        data class Failed(val outcome: RouteLaunchOutcome.Failure) : NativePreview

        /** Google guidance became active within the confirm window; [outcome] is the success result. */
        data class Confirmed(val outcome: RouteLaunchOutcome, val startedAtMs: Long) : NativePreview

        /**
         * The preview is on screen with [stopCount] intermediate stops, but guidance was not
         * confirmed; [lateStart] is what [GoogleStartPresser] goes on with once the plan is
         * recorded.
         */
        data class Shown(
            val stopCount: Int,
            val startedAtMs: Long,
            val lateStart: GoogleStartPresser.Launch,
        ) : NativePreview
    }

    /**
     * Appends [stopTarget] after the pending stops and before the final destination without a
     * launch: the plan's current target stays and guidance continues on the same leg.
     */
    private suspend fun appendGoogleStop(
        route: NavigationStateStore.Route,
        request: RouteLaunchRequest,
        stopTarget: NavigationStateStore.RouteTarget,
        pending: List<NavigationStateStore.RouteTarget>,
    ): RouteLaunchOutcome {
        val current = route.currentTarget ?: pending.first()
        val finalTarget = plans.finalTargetOf(route)
        val remaining = route.remainingStops.dropLast(1) + stopTarget + finalTarget
        if (!host.markSent()) return RouteLaunchOutcome.Failure(RouteLaunchFailure.TIMEOUT)
        state.set(
            route.copy(
                waypoints = plans.pendingWaypoints(current, remaining),
                remainingStops = remaining,
                strategy = GoogleMultistopMode.LEGS,
            ),
        )
        return RouteLaunchOutcome.StopAdded(
            provider = GOOGLE_MAPS_PROVIDER_NAME,
            destination = request.destination.label,
            mode = GoogleMultistopMode.LEGS.wire,
            guidingTo = current.label,
            relaunched = false,
        )
    }

    /**
     * Relaunches Google Maps to [stopTarget] when the plan already heads to the final
     * destination: the plan becomes the new stop followed by the final destination and the
     * outcome reports `relaunched = true`.
     *
     * The plan is recorded as soon as the provider accepted the Start, still inside the launch
     * lambda: the split-aware flow then restores the split pair (a suspension), and a watcher
     * tick in that window would otherwise see only the provider's unplanned fresh route and end
     * the previous plan as cancelled. A split restore failure afterwards keeps the stop and its
     * plan; the launch flow only adds a warning.
     */
    private suspend fun relaunchGoogleStop(
        provider: NavigationProvider,
        route: NavigationStateStore.Route,
        request: RouteLaunchRequest,
        stopTarget: NavigationStateStore.RouteTarget,
    ): RouteLaunchOutcome {
        val finalTarget = plans.finalTargetOf(route)
        val plan = GooglePlanCommit.PlanCommit(
            providerId = provider.id,
            destinationLabel = route.destination.ifBlank { finalTarget.label },
            routingQuery = route.destinationQuery,
            destinationLat = route.destinationLat,
            destinationLon = route.destinationLon,
            currentTarget = stopTarget,
            remainingStops = listOf(finalTarget),
            strategy = GoogleMultistopMode.LEGS,
            startedAtMs = 0L,
            sourceRef = request.sourceRef ?: route.sourceRef,
            contentOrigin = request.contentOrigin.merge(route.origin),
        )
        return host.splitLaunch(go = request.autoGo) {
            when (val result = provider.execute(
                NavigationCommand.Start(destination = stopTarget.routingText, waypoints = emptyList()),
            )) {
                is NavigationResult.Ok -> {
                    val planned = googleStopAdded(provider, request, stopTarget, relaunched = true)
                    plans.commitPlan(
                        plan.copy(startedAtMs = plans.launchedAtMs(provider.id, stopTarget.routingText)),
                        request.postLaunchDeadlineMs,
                    )
                    planned
                }
                is NavigationResult.Degraded -> {
                    host.restoreTrackedLabel(provider.id, route.destination)
                    RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
                }
                is NavigationResult.Unsupported -> RouteLaunchOutcome.Failure(RouteLaunchFailure.UNSUPPORTED)
                is NavigationResult.Failed -> launchFailure(result.reason)
            }
        }
    }

    /** `stop_added` for a Google Maps relaunch or append; the relaunch schedules the foreground check. */
    private fun googleStopAdded(
        provider: NavigationProvider,
        request: RouteLaunchRequest,
        stopTarget: NavigationStateStore.RouteTarget,
        relaunched: Boolean,
    ): RouteLaunchOutcome.StopAdded {
        host.checkForeground(provider.id)
        return RouteLaunchOutcome.StopAdded(
            provider = GOOGLE_MAPS_PROVIDER_NAME,
            destination = request.destination.label,
            mode = GoogleMultistopMode.LEGS.wire,
            guidingTo = stopTarget.label,
            relaunched = relaunched,
        )
    }

    /**
     * `add_stop` in the `native` strategy: re-opens the preview with the pending stops,
     * [stopTarget] and the final destination, presses Start and reports `stop_added` only when
     * Google guidance is confirmed; otherwise the preview is reported and its plan recorded
     * with a preview deadline.
     *
     * [pending] lists only the intermediate stops still ahead: [RouteStatusService]'s
     * [NativeStopProgress] drops each stop already driven past from the plan, so a passed stop
     * is not offered to the preview again.
     */
    private suspend fun nativeAddStop(
        provider: NavigationProvider,
        route: NavigationStateStore.Route,
        request: RouteLaunchRequest,
        stopTarget: NavigationStateStore.RouteTarget,
        pending: List<NavigationStateStore.RouteTarget>,
    ): RouteLaunchOutcome {
        val finalTarget = plans.finalTargetOf(route)
        val intermediates = pending + stopTarget
        val first = intermediates.first()
        val remaining = intermediates.drop(1) + finalTarget
        val finalLabel = route.destination.ifBlank { finalTarget.label }
        val deadlineMs = request.postLaunchDeadlineMs
        val preview = launchNativePreview(
            destinationRouting = finalTarget.routingText,
            waypoints = intermediates.map { it.routingText },
            deadlineMs = deadlineMs,
        ) { dropped ->
            host.checkForeground(provider.id)
            RouteLaunchOutcome.StopAdded(
                provider = GOOGLE_MAPS_PROVIDER_NAME,
                destination = request.destination.label,
                warnings = droppedWaypointWarnings("$DROPPED_WAYPOINTS_PREFIX$dropped"),
                mode = GoogleMultistopMode.NATIVE.wire,
                guidingTo = first.label,
                relaunched = true,
            )
        }
        val plan = GooglePlanCommit.PlanCommit(
            providerId = provider.id,
            destinationLabel = finalLabel,
            routingQuery = route.destinationQuery,
            destinationLat = route.destinationLat,
            destinationLon = route.destinationLon,
            currentTarget = first,
            remainingStops = remaining,
            strategy = GoogleMultistopMode.NATIVE,
            startedAtMs = 0L,
            sourceRef = request.sourceRef ?: route.sourceRef,
            contentOrigin = request.contentOrigin.merge(route.origin),
        )
        return when (preview) {
            is NativePreview.Failed -> preview.outcome
            is NativePreview.Confirmed -> {
                plans.commitPlan(plan.copy(startedAtMs = preview.startedAtMs), deadlineMs)
                preview.outcome
            }
            is NativePreview.Shown -> {
                plans.commitPlan(
                    plan.copy(
                        startedAtMs = preview.startedAtMs,
                        previewDeadlineMs = nowMs() + AssistantBudgets.PREVIEW_CONFIRM_WINDOW_MS,
                    ),
                    deadlineMs,
                )
                lateStart.watch(preview.lateStart)
                RouteLaunchOutcome.PreviewShown(
                    provider = GOOGLE_MAPS_PROVIDER_NAME,
                    destination = finalLabel,
                    stopCount = preview.stopCount,
                    mode = GoogleMultistopMode.NATIVE.wire,
                )
            }
        }
    }

    /**
     * Opens the Google Maps directions preview to [destinationRouting] with [waypoints]
     * (`GoogleMapsUris.route` with `startGuidance = false`: all stops shown, no `dir_action`)
     * and presses Start through the split-aware flow with the Google start-button seams. The
     * flow receives [deadlineMs] so all its waits are clamped to the tool budget with the
     * restore reserve kept free. A preview already on screen does not fail the launch: Maps
     * replaces it in place, so the flow waits for its header to change. An unchanged header is
     * pressed only when that preview was of this same trip, after
     * [GoogleStartPresser.STALE_SETTLE_MS].
     *
     * The confirmation window of [AssistantBudgets.NATIVE_START_CONFIRM_MS] is measured from
     * the actual Start-button press, captured through [NavigateSplitFlow.Config.onGoPressed]
     * ([launchStartedAtMs] is the fallback when no press was captured), and is capped by
     * [deadlineMs]; the Start-button wait keeps the existing `NATIVE_START_CONFIRM_MS` and
     * remaining post-launch cap. The confirmed guidance must be Google Maps evidence (active
     * guidance or route facts) stamped at or after that press ([guidanceSeenSince]). A
     * previously active Google route that keeps updating the hub while the preview opens also
     * satisfies the freshness stamp (L2); [buildOutcome] receives the count of waypoints
     * dropped from the link and builds the claimed success result once the preview launched.
     *
     * A launch that never opened Maps (not installed, refused, URL too long, exception) keeps
     * its typed [RouteLaunchOutcome.Failure] as [NativePreview.Failed]; only a real open whose
     * Start press or confirmation misses (including a flow that ran out of budget) becomes
     * [NativePreview.Shown].
     */
    private suspend fun launchNativePreview(
        destinationRouting: String,
        waypoints: List<String>,
        deadlineMs: Long?,
        buildOutcome: (dropped: Int) -> RouteLaunchOutcome,
    ): NativePreview {
        val confirmCapMs = postLaunchBudgetMs(nowMs, deadlineMs, AssistantBudgets.NATIVE_START_CONFIRM_MS)
        val isSameTrip = isShownPreviewOf(waypoints + destinationRouting)
        var launched: RouteLaunchOutcome? = null
        var launchStartedAtMs = 0L
        var pressedAtMs: Long? = null
        var shownStops = waypoints.size
        var hold: GoogleStartPresser.PreviewHold? = null
        var generation = lateStart.generation
        val flowOutcome = host.previewLaunch(
            NavigateSplitFlow.Config(
                buttonTimeoutMs = confirmCapMs,
                deadlineMs = deadlineMs,
                onGoPressed = { pressedAtMs = it },
                staleSettle = NavigateSplitFlow.StaleSettle(
                    settleMs = GoogleStartPresser.STALE_SETTLE_MS,
                    acceptsUnchanged = isSameTrip,
                ) {
                    isReplacedPreview(hold?.staleKey)
                },
                isButtonHeld = { lateStart.isHeld(hold) },
            ),
        ) {
            val built = GoogleMapsUris.route(destinationRouting, waypoints, startGuidance = false)
                ?: return@previewLaunch RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
            generation = lateStart.generation
            val staleKey = lateStart.previewKey()
            val failure = host.launchUri(built.url)
            if (failure != null) return@previewLaunch failure
            launchStartedAtMs = nowMs()
            hold = GoogleStartPresser.PreviewHold(launchStartedAtMs, staleKey, isSameTrip)
            shownStops = built.usedWaypoints.size
            val outcome = buildOutcome(built.droppedWaypoints)
            launched = outcome
            outcome
        }
        val claimed = launched ?: return NativePreview.Failed(
            flowOutcome as? RouteLaunchOutcome.Failure ?: RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED),
        )
        if (claimed is RouteLaunchOutcome.Failure) return NativePreview.Failed(claimed)
        val shown = NativePreview.Shown(
            shownStops,
            launchStartedAtMs,
            GoogleStartPresser.Launch(
                generation,
                hold ?: GoogleStartPresser.PreviewHold(launchStartedAtMs, staleKey = null),
                pressedAtMs,
            ),
        )
        if (flowOutcome is RouteLaunchOutcome.Failure) {
            Log.i(TAG, "native preview: start not confirmed (${flowOutcome.reason})")
            return shown
        }
        val confirmed = awaitGoogleGuidance(host, nowMs, deadlineMs, pressedAtMs ?: launchStartedAtMs)
        Log.i(TAG, "native preview: stopCount=$shownStops confirmed=$confirmed")
        // The flow's outcome carries the warning of a split screen that did not come back.
        return if (confirmed) NativePreview.Confirmed(flowOutcome, launchStartedAtMs) else shown
    }

    /** True when the tracked plan is a still unconfirmed preview of exactly [stops], in order. */
    private fun isShownPreviewOf(stops: List<String>): Boolean {
        val plan = state.current()?.takeIf { it.previewDeadlineMs != null } ?: return false
        return (listOfNotNull(plan.currentTarget) + plan.remainingStops).map { it.routingText } == stops
    }

    /** True once the preview on screen reads differently from [staleKey], the one before the launch. */
    private fun isReplacedPreview(staleKey: String?): Boolean {
        val key = lateStart.previewKey()
        return staleKey != null && key != null && key != staleKey
    }

    private companion object {
        // Logged under RouteStarter so the LogRecorder allowlist keeps the native-preview line.
        const val TAG = "RouteStarter"
        const val GOOGLE_MAPS_PROVIDER_NAME = "google_maps"
    }
}

/**
 * Plan records written into [NavigationStateStore] for a Google Maps route: the plan shape
 * one start commits, the destination target resolution, the pending-stop queue maths, the
 * planned-stop duplicate match of `add_stop` and the post-launch re-geocode that anchors a text
 * final destination (D2.2, D2.3, D3.5).
 */
private class GooglePlanCommit(
    private val state: NavigationStateStore,
    private val nowMs: () -> Long,
    private val host: GoogleRoutePlanHost,
) {

    /** The stop list and strategy one start path records as its plan. */
    data class StopPlan(
        val currentTarget: NavigationStateStore.RouteTarget,
        val remainingStops: List<NavigationStateStore.RouteTarget>,
        val strategy: GoogleMultistopMode,
    )

    /** One Google Maps route plan to record in [NavigationStateStore]. */
    data class PlanCommit(
        val providerId: String,
        val destinationLabel: String,
        val routingQuery: String,
        val destinationLat: Double?,
        val destinationLon: Double?,
        val currentTarget: NavigationStateStore.RouteTarget,
        val remainingStops: List<NavigationStateStore.RouteTarget>,
        val strategy: GoogleMultistopMode,
        val startedAtMs: Long,
        val previewDeadlineMs: Long? = null,
        /** A text final destination to re-geocode while the plan anchors no coordinates yet. */
        val anchorDestination: RouteDestination? = null,
        /** Content-free calendar-event key (Section 4.4.4); marks the persisted plan for O-3 scrubbing. */
        val sourceRef: String? = null,
        /** Provenance of the destination data (D-9); non-CAR plans are scrubbed before persistence. */
        val contentOrigin: ContentOrigin = ContentOrigin.CAR,
    )

    /** A plan commit from a resolved destination plus its target and stop lists. */
    @Suppress("LongParameterList") // one parameter per PlanCommit field: plan builder mirror
    fun planCommit(
        providerId: String,
        destination: RouteDestination,
        stops: StopPlan,
        startedAtMs: Long = 0L,
        previewDeadlineMs: Long? = null,
        sourceRef: String? = null,
        contentOrigin: ContentOrigin = ContentOrigin.CAR,
    ): PlanCommit {
        val routing = routingText(destination)
        val coords = coordinatesOf(destination)
        return PlanCommit(
            providerId = providerId,
            destinationLabel = destination.label.trim().ifEmpty { routing },
            routingQuery = routing,
            destinationLat = coords?.first,
            destinationLon = coords?.second,
            currentTarget = stops.currentTarget,
            remainingStops = stops.remainingStops,
            strategy = stops.strategy,
            startedAtMs = startedAtMs,
            previewDeadlineMs = previewDeadlineMs,
            anchorDestination = destination.takeIf { it is RouteDestination.Text },
            sourceRef = sourceRef,
            contentOrigin = contentOrigin,
        )
    }

    /**
     * Records [plan] in [NavigationStateStore]: final destination label and routing query, the
     * stop Maps guides to now, the ordered stops after it (ending with the final destination)
     * and the strategy; the stored waypoints mirror the pending intermediate stops' routing
     * texts. A text final destination without coordinates is re-geocoded within [deadlineMs]
     * and, when the plan is still the tracked route afterwards, its final target and the route
     * coordinates are filled from the anchor only when the anchor is precise enough (D3.5); an
     * imprecise anchor leaves the plan's target and route coordinates untouched. Coordinates the
     * provider stored for another destination (a first leg) are never copied onto the final
     * destination.
     */
    suspend fun commitPlan(plan: PlanCommit, deadlineMs: Long?) {
        val tracked = NavigationStateStore.Route(
            providerId = plan.providerId,
            destination = plan.destinationLabel,
            waypoints = pendingWaypoints(plan.currentTarget, plan.remainingStops),
            startedAtMs = plan.startedAtMs,
            destinationLat = plan.destinationLat,
            destinationLon = plan.destinationLon,
            routingQuery = plan.routingQuery,
            currentTarget = plan.currentTarget,
            remainingStops = plan.remainingStops,
            strategy = plan.strategy,
            previewDeadlineMs = plan.previewDeadlineMs,
            sourceRef = plan.sourceRef,
            origin = plan.contentOrigin,
        )
        state.set(tracked)
        if (plan.destinationLat != null && plan.destinationLon != null) return
        val anchorDestination = plan.anchorDestination ?: return
        val anchor = host.destinationAnchor(anchorDestination, deadlineMs) ?: return
        if (!anchor.isPreciseAnchor()) return
        if (state.current() != tracked) return
        state.set(tracked.withFinalAnchor(anchor))
    }

    /** Fills the final target's coordinates and the route's from [anchor] when it is precise (D3.5). */
    private fun NavigationStateStore.Route.withFinalAnchor(anchor: RouteAnchor): NavigationStateStore.Route {
        if (!anchor.isPreciseAnchor()) return this
        val finalTarget = remainingStops.lastOrNull() ?: currentTarget
        val anchored = finalTarget?.copy(lat = anchor.lat, lon = anchor.lon, precision = anchor.precision)
        val updatedRemaining = if (remainingStops.isNotEmpty() && anchored != null) {
            remainingStops.dropLast(1) + anchored
        } else {
            remainingStops
        }
        val updatedCurrent = if (remainingStops.isEmpty()) anchored else currentTarget
        return copy(
            destinationLat = anchor.lat,
            destinationLon = anchor.lon,
            currentTarget = updatedCurrent,
            remainingStops = updatedRemaining,
        )
    }

    /** Routing texts of the stops left from [currentTarget] on, excluding the final destination. */
    fun pendingWaypoints(
        currentTarget: NavigationStateStore.RouteTarget,
        remainingStops: List<NavigationStateStore.RouteTarget>,
    ): List<String> =
        if (remainingStops.isEmpty()) {
            emptyList()
        } else {
            listOf(currentTarget.routingText) + remainingStops.dropLast(1).map { it.routingText }
        }

    /** The plan target of [destination]: coordinates known for a coordinate destination, text otherwise. */
    fun targetOf(destination: RouteDestination): NavigationStateStore.RouteTarget {
        val routing = routingText(destination)
        val label = destination.label.trim().ifEmpty { routing }
        return when (destination) {
            is RouteDestination.Coordinates -> NavigationStateStore.RouteTarget(
                label = label,
                routingText = routing,
                lat = destination.lat,
                lon = destination.lon,
                precision = AddressPrecision.HOUSE,
            )
            is RouteDestination.Text -> NavigationStateStore.RouteTarget(label = label, routingText = routing)
        }
    }

    /** Coordinates of a coordinate destination, null for text. */
    private fun coordinatesOf(destination: RouteDestination): Pair<Double, Double>? =
        (destination as? RouteDestination.Coordinates)?.let { it.lat to it.lon }

    /** The launch stamp the provider stored for this launch, or [nowMs] when no route matched it. */
    fun launchedAtMs(providerId: String, routing: String): Long {
        val tracked = state.current()
        return if (tracked != null && tracked.providerId == providerId && tracked.destination == routing) {
            tracked.startedAtMs
        } else {
            nowMs()
        }
    }

    /** The final destination target of [route]: the plan's last remaining stop or its current target. */
    fun finalTargetOf(route: NavigationStateStore.Route): NavigationStateStore.RouteTarget {
        route.remainingStops.lastOrNull()?.let { return it }
        route.currentTarget?.let { return it }
        return NavigationStateStore.RouteTarget(
            label = route.destination.ifBlank { route.destinationQuery },
            routingText = route.destinationQuery,
            lat = route.destinationLat,
            lon = route.destinationLon,
        )
    }

    /** Intermediate stops of [route]'s plan that are still to drive to, starting at its current target. */
    fun pendingTargets(route: NavigationStateStore.Route): List<NavigationStateStore.RouteTarget> {
        val current = route.currentTarget ?: return emptyList()
        if (route.remainingStops.isEmpty()) return emptyList()
        return listOf(current) + route.remainingStops.dropLast(1)
    }

    /**
     * The planned stop of [route] that [stopTarget] repeats, or null when it is a new stop.
     *
     * Candidates are the route's current target, its remaining stops and [finalTargetOf] as the
     * final destination fallback. [stopTarget] repeats a candidate when both routing texts are
     * equal after trimming, collapsing whitespace and lowercasing, or when both points lie within
     * [RouteStatusService.ARRIVAL_RADIUS_METERS] and at least one routing text is coordinate
     * shaped ([parseRouteCoordinates]): the same place named once by its address and once by its
     * coordinates is one stop, while two distinct named places near each other stay separate.
     *
     * The coordinate match needs a known point on both sides, so a re-added stop in a different
     * shape is only caught when both shapes carry a point: an address-text stop without
     * coordinates does not match a coordinate-shaped planned target, and a text planned target
     * without an anchor does not match a re-added coordinate stop. Same-shape re-adds (equal
     * normalized text, or two coordinate-shaped targets) are always detected.
     */
    fun plannedStopMatch(
        route: NavigationStateStore.Route,
        stopTarget: NavigationStateStore.RouteTarget,
    ): NavigationStateStore.RouteTarget? {
        fun normalized(text: String): String = text.trim().replace(WHITESPACE, " ").lowercase(Locale.ROOT)

        fun pointOf(target: NavigationStateStore.RouteTarget): Pair<Double, Double>? {
            val lat = target.lat
            val lon = target.lon
            if (lat != null && lon != null) return lat to lon
            return parseRouteCoordinates(target.routingText)
        }

        fun matches(planned: NavigationStateStore.RouteTarget): Boolean {
            if (normalized(planned.routingText) == normalized(stopTarget.routingText)) return true
            val coordinateShaped = parseRouteCoordinates(planned.routingText) != null ||
                parseRouteCoordinates(stopTarget.routingText) != null
            if (!coordinateShaped) return false
            val plannedPoint = pointOf(planned) ?: return false
            val stopPoint = pointOf(stopTarget) ?: return false
            return PlaceGeometry.distanceMeters(
                plannedPoint.first, plannedPoint.second, stopPoint.first, stopPoint.second,
            ) <= RouteStatusService.ARRIVAL_RADIUS_METERS
        }

        val planned = listOfNotNull(route.currentTarget) + route.remainingStops + finalTargetOf(route)
        return planned.firstOrNull { matches(it) }
    }
}

/** Operations of [RouteStarter] the [GoogleRoutePlan] collaborator delegates to. */
internal interface GoogleRoutePlanHost {
    /** Runs one launch through the split-aware flow for a Google Maps auto-start route. */
    suspend fun splitLaunch(
        go: Boolean,
        launch: suspend () -> RouteLaunchOutcome,
    ): RouteLaunchOutcome

    /** Runs a `native` preview launch through the split-aware flow with the Google seams and button wait. */
    suspend fun previewLaunch(
        cfg: NavigateSplitFlow.Config,
        launch: suspend () -> RouteLaunchOutcome,
    ): RouteLaunchOutcome

    /** Waits [ms] for the preview launch flow. */
    suspend fun wait(ms: Long)

    /** Records that the launch is about to commit; false when it was given up and must not. */
    suspend fun markSent(): Boolean

    /** Opens [uri] in an installed Google Maps package; null on success, a typed failure otherwise. */
    fun launchUri(uri: String): RouteLaunchOutcome.Failure?

    /** Schedules the foreground check and builds the started outcome for [provider]. */
    fun started(
        provider: NavigationProvider,
        destination: RouteDestination,
        warnings: List<String>,
        approximate: Boolean,
    ): RouteLaunchOutcome.Started

    /** Resolves the tracked destination anchor within [deadlineMs] (D3.5). */
    suspend fun destinationAnchor(destination: RouteDestination, deadlineMs: Long?): RouteAnchor?

    /** Assesses the route range within [deadlineMs]. */
    suspend fun assess(destination: RouteDestination, deadlineMs: Long?): RouteAssessment

    /** Schedules the non-blocking foreground check for [providerId]. */
    fun checkForeground(providerId: String)

    /** Restores the tracked human destination [label] after a provider reissue. */
    fun restoreTrackedLabel(providerId: String, label: String)
}

/**
 * Waits for Google Maps guidance evidence updated no earlier than [sinceMs] (the Start press,
 * or the launch when no press was captured) in [NavGuidanceHub] until the window ending at
 * [sinceMs] + [AssistantBudgets.NATIVE_START_CONFIRM_MS], capped by [deadlineMs].
 *
 * The wait budget is that end minus the current time, computed once: a deadline is never
 * subtracted twice. Polling goes through [host]'s launch wait and is also bounded by the
 * accumulated poll time, so a frozen clock still terminates deterministically.
 */
private suspend fun awaitGoogleGuidance(
    host: GoogleRoutePlanHost,
    nowMs: () -> Long,
    deadlineMs: Long?,
    sinceMs: Long,
): Boolean {
    val windowEndMs = minOf(sinceMs + AssistantBudgets.NATIVE_START_CONFIRM_MS, deadlineMs ?: Long.MAX_VALUE)
    val budgetMs = (windowEndMs - nowMs()).coerceAtLeast(0L)
    var waited = 0L
    while (true) {
        if (isGoogleGuidanceSince(nowMs, sinceMs)) return true
        if (waited >= budgetMs) return false
        val step = minOf(GOOGLE_GUIDANCE_POLL_MS, budgetMs - waited)
        host.wait(step)
        waited += step
    }
}

/** True when the hub holds Google Maps guidance evidence updated at or after [sinceMs]. */
internal fun isGoogleGuidanceSince(nowMs: () -> Long, sinceMs: Long): Boolean {
    val hub = NavGuidanceHub.snapshot(nowMs())
    return hub.guidanceSeenSince(NavGuidanceHub.GuidanceFamily.GOOGLE, NavGuidanceHub.activeFamily(), sinceMs)
}

/**
 * Time left for post-launch enrichment: [fallbackMs] when no [deadlineMs] is set, otherwise
 * the remaining time up to [deadlineMs] capped at [fallbackMs] (never negative).
 */
private fun postLaunchBudgetMs(nowMs: () -> Long, deadlineMs: Long?, fallbackMs: Long): Long =
    if (deadlineMs == null) fallbackMs else (deadlineMs - nowMs()).coerceIn(0L, fallbackMs)

/** Stops a route already carries: its plan's pending stops, or the legacy waypoints when it has no plan. */
internal fun googlePendingStopCount(route: NavigationStateStore.Route): Int =
    if (route.currentTarget != null) route.remainingStops.size else route.waypoints.size

/** True when the destination or any stop is text or was flagged approximate by the resolver. */
internal fun isApproximateStart(request: RouteLaunchRequest): Boolean =
    request.approximate || request.destination is RouteDestination.Text ||
        request.via.any { it is RouteDestination.Text }

/** Model-facing warnings for waypoints that did not fit the navigator's route link. */
internal fun droppedWaypointWarnings(reason: String): List<String> {
    if (!reason.startsWith(DROPPED_WAYPOINTS_PREFIX)) return emptyList()
    val count = reason.removePrefix(DROPPED_WAYPOINTS_PREFIX).toIntOrNull()?.takeIf { it > 0 }
        ?: return emptyList()
    val text = if (count == 1) {
        "1 stop did not fit in the navigation link and was not added"
    } else {
        "$count stops did not fit in the navigation link and were not added"
    }
    return listOf(text)
}

/** Maps a provider failure detail tag to the typed launch failure. */
internal fun launchFailure(reason: String): RouteLaunchOutcome = when (reason) {
    FAILED_NOT_INSTALLED_GOOGLE, FAILED_NOT_INSTALLED_LEGACY ->
        RouteLaunchOutcome.Failure(RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED)
    FAILED_LAUNCH_REFUSED_GOOGLE -> RouteLaunchOutcome.Failure(RouteLaunchFailure.LAUNCH_FAILED)
    else -> RouteLaunchOutcome.Failure(RouteLaunchFailure.FAILED)
}

/** What the provider receives as its destination or waypoint text. */
internal fun routingText(destination: RouteDestination): String = when (destination) {
    is RouteDestination.Coordinates -> formatCoordinates(destination.lat, destination.lon)
    is RouteDestination.Text -> destination.query.trim()
}

/**
 * A point as the `lat,lon` text the providers parse back with `parseRouteCoordinates`: six
 * decimals at most, trailing zeros stripped, plain notation.
 */
internal fun formatCoordinates(lat: Double, lon: Double): String =
    "${plainCoordinate(lat)},${plainCoordinate(lon)}"

private fun plainCoordinate(value: Double): String =
    BigDecimal.valueOf(value)
        .setScale(COORDINATE_SCALE, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString()

private const val TAG = "RouteStarter"
private const val GOOGLE_MAPS_PROVIDER_NAME = "google_maps"
private const val GOOGLE_GUIDANCE_POLL_MS = 250L
private const val COORDINATE_SCALE = 6

/** Warning of a Google Maps `add_stop` whose stop is already on the tracked route plan. */
private const val DUPLICATE_STOP_WARNING = "already on the route"

private val WHITESPACE = Regex("\\s+")

/** Prefix of the Google Maps `Degraded` reason carrying the number of dropped waypoints. */
internal const val DROPPED_WAYPOINTS_PREFIX = "waypoints_dropped_"

// Provider detail tags mapped to typed launch failures; kept equal to the providers' own tags.
private const val FAILED_NOT_INSTALLED_GOOGLE = "google_maps_not_installed"
private const val FAILED_NOT_INSTALLED_LEGACY = "navigator_not_installed"
private const val FAILED_LAUNCH_REFUSED_GOOGLE = "google_maps_launch_failed"
