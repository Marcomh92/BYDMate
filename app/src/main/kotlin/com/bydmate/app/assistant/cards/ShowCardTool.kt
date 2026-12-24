package com.bydmate.app.assistant.cards

import android.util.Log
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.DESTINATION_UNKNOWN_HINT
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Result statuses of `show_card` (Appendix A). */
enum class ShowCardStatus {
    /** The card is staged for the reply's anchor. */
    STAGED,

    /** `show_card{ref:"route"}` found no active route. */
    NO_ACTIVE_ROUTE,

    /** The route state did not answer in time; whether a route is active is unknown. */
    ROUTE_TIMEOUT,

    /** The route state source is unavailable; whether a route is active is unknown. */
    ROUTE_UNAVAILABLE,

    /** The route state source failed; whether a route is active is unknown. */
    ROUTE_FAILED,
}

/**
 * `show_card{ref, image_ref?}`: stages the entity card for a place, charger, contact, weather
 * report, calendar event (`e`), reminder (`r`), message card for a thread (`t`), or the active
 * route with `"route"` (Sections 4.7, 4.11 and 4.12; Appendix A).
 *
 * The optional `image_ref` is an opaque ref returned by `web_search` with `kind:"image"`; it is
 * attached to [EntityCard.imageRef] on the staged card and resolved through [ImageRefStore]
 * during validation, so an unknown or URL-shaped ref fails with `invalid_args` and the hint
 * `image ref not found`. A supplied `image_ref` is checked before any entity lookup, detail
 * upgrade or route read, so an invalid ref fails without side effects. The store is read from
 * the [ToolContext] attachment [IMAGE_REFS_ATTACHMENT] when attached, else from the store passed
 * to the constructor — a fresh per-tool instance unless DI supplies the shared `@Singleton`
 * store. Without `image_ref` the staged card carries no image.
 *
 * A summary entity is upgraded to its detail through [upgrader] within
 * `AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS`; on timeout, failure or a null result the card
 * shows what is already known, so the call never blocks the turn indefinitely. The card is
 * normalized by [CardValidator] before it is staged ([stageCardWithImageRefs]): over-length text
 * is shortened and reported in the result's `warnings`. Success is
 * `{"ok":true,"status":"staged","card":"k<n>","warnings":[...],"hint"?}` (`warnings` only when text
 * was shortened, `hint` only on a route card whose destination is hidden); structural failures
 * (`invalid_args`) carry a hint.
 *
 * `ref:"route"` stages the active route card. It fails `no_active_route` only when the route
 * source reports that no route is active; when the route state cannot be read it fails
 * `route_timeout`, `route_unavailable` or `route_failed` with a hint not to claim whether a route
 * is active. An active route whose destination the navigator hides still stages its card: the
 * title is the destination, else the route's current target, else the generic localized route
 * title ([CardTextProvider.routeTitle]), and the result carries the destination-unknown hint.
 *
 * The entity store and the card stager are read from the turn's [ToolContext] attachments through
 * [entityStore] and [cardStager]; a turn without them fails with `internal_error`. The tool is
 * unavailable while cards are off ([availability]).
 */
class ShowCardTool(
    private val factory: EntityCardFactory = EntityCardFactory(),
    private val upgrader: EntityDetailUpgrader = EntityDetailUpgrader.None,
    private val availability: CardAvailability = CardAvailability.AlwaysOn,
    private val imageRefs: ImageRefStore = ImageRefStore(),
) : Tool {
    override val name: String = "show_card"

    override val description: String =
        "Show the card for something you found: a place, charger, contact or weather ref, an event (e), reminder " +
            "(r) or message thread (t) ref, or \"route\" for the active route. Include your spoken reply in the " +
            "same response as this call; a card call without it wastes a round. Its buttons (Navigate, Call, " +
            "Add stop) work on their own. Optionally pass image_ref from web_search kind image to show one image " +
            "on the card."

    override val schema: ToolSchema = ToolSchema {
        string("ref")
        string(
            "image_ref",
            description = "Image ref from web_search kind image",
            maxLength = 16,
            truncate = true,
        )
        required("ref")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.UI,
        concurrency = ToolConcurrency.EXCLUSIVE,
        automation = ToolAutomation.DENIED,
        finalWhenOk = true,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = availability.isEnabled()

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val stager = ctx.cardStager() ?: return ToolResult.internalError()
        val store = ctx.entityStore() ?: return ToolResult.internalError()
        stager.recordCardToolCall()
        val rawRef = args.string("ref") ?: return ToolResult.invalidArgs(MISSING_REF_HINT)
        val ref = EntityRef.parseOrNull(rawRef.trim()) ?: return ToolResult.invalidArgs(malformedRefHint(rawRef))
        val imageRef = args.string("image_ref")?.trim()?.takeIf { it.isNotEmpty() }
        val imageStore = ctx.imageRefStore() ?: imageRefs
        CardValidator.imageRefError(imageRef, imageStore)?.let { return ToolResult.invalidArgs(it) }
        if (ref.isRoute) return stageRouteCard(stager, imageRef, imageStore)
        val stored = store.get(ref) ?: return ToolResult.invalidArgs(unknownRefHint(ref.value))
        if (stored is Entity.Address) return ToolResult.invalidArgs(addressRefHint(ref.value))
        val entity = upgradeIfSummary(stored, store)
        val cardId = stager.nextCardId()
        val card: CardSpec = when (entity) {
            is Entity.Thread -> factory.messageCard(cardId, entity).copy(imageRef = imageRef)
            else -> factory.card(cardId, entity)?.copy(imageRef = imageRef)
                ?: return ToolResult.invalidArgs(addressRefHint(ref.value))
        }
        return stageCardWithImageRefs(
            card = card,
            stager = stager,
            status = ShowCardStatus.STAGED,
            imageRefs = imageStore,
        )
    }

    private suspend fun stageRouteCard(
        stager: CardStager,
        imageRef: String?,
        imageRefs: ImageRefStore,
    ): ToolResult {
        return when (val outcome = readRouteOutcome()) {
            is RouteStatusOutcome.Active -> stageActiveRouteCard(outcome.route, stager, imageRef, imageRefs)
            RouteStatusOutcome.None -> ToolResult.fail(ShowCardStatus.NO_ACTIVE_ROUTE, hint = NO_ROUTE_HINT)
            is RouteStatusOutcome.Failure -> routeFailure(outcome.reason)
            else -> ToolResult.fail(ShowCardStatus.ROUTE_FAILED, hint = ROUTE_UNKNOWN_HINT)
        }
    }

    /**
     * Stages the card of an active [route] for [stager]. The title is the destination when known,
     * else the tracked current target, else the generic localized route title; a hidden destination
     * attaches [DESTINATION_UNKNOWN_HINT] to the staged result. No destination is fabricated.
     */
    private fun stageActiveRouteCard(
        route: ActiveRoute,
        stager: CardStager,
        imageRef: String?,
        imageRefs: ImageRefStore,
    ): ToolResult {
        val destination = route.destination.nonBlankOrNull()
        val title = destination ?: route.currentTarget.nonBlankOrNull() ?: factory.text.routeTitle()
        val hint = if (destination == null) DESTINATION_UNKNOWN_HINT else null
        return stageCardWithImageRefs(
            card = factory.routeCard(stager.nextCardId(), route, title).copy(imageRef = imageRef),
            stager = stager,
            status = ShowCardStatus.STAGED,
            imageRefs = imageRefs,
            hint = hint,
        )
    }

    private fun routeFailure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.TIMEOUT -> ToolResult.fail(ShowCardStatus.ROUTE_TIMEOUT, hint = ROUTE_UNKNOWN_HINT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(ShowCardStatus.ROUTE_UNAVAILABLE, hint = ROUTE_UNKNOWN_HINT)
        else -> ToolResult.fail(ShowCardStatus.ROUTE_FAILED, hint = ROUTE_UNKNOWN_HINT)
    }

    @Suppress("TooGenericExceptionCaught") // a throwing port is reported as route_failed, never as no route
    private suspend fun readRouteOutcome(): RouteStatusOutcome? = try {
        factory.routes.current()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Route status failed", error)
        null
    }

    private suspend fun upgradeIfSummary(entity: Entity, store: EntityStore): Entity {
        if (entity.level != EntityLevel.SUMMARY) return entity
        val upgraded = fetchDetail(entity)
        if (upgraded == null || upgraded.ref != entity.ref) return entity
        return store.upgrade(upgraded)
    }

    @Suppress("TooGenericExceptionCaught") // detail upgrade is an enrichment: any failure shows what is known
    private suspend fun fetchDetail(entity: Entity): Entity? = try {
        withTimeoutOrNull(AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS) { upgrader.upgrade(entity) }
    } catch (ignored: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Detail upgrade failed for ${entity.ref.value}", error)
        null
    }
}

private const val TAG = "ShowCardTool"
private const val MAX_ECHOED_REF_CHARS = 32
private const val MISSING_REF_HINT = "Missing required parameter \"ref\"."
private const val NO_ROUTE_HINT = "No route is active; there is no route card to show."
private const val ROUTE_UNKNOWN_HINT =
    "The active route state is unavailable right now; do not claim whether a route is active."
private const val VALID_REFS_HINT =
    "show_card takes a place ref (p), charger ref (p), contact ref (c), weather ref (w), event ref (e), " +
        "reminder ref (r), message thread ref (t), or \"route\"."

private fun malformedRefHint(raw: String): String =
    "\"${raw.take(MAX_ECHOED_REF_CHARS)}\" is not a valid ref. $VALID_REFS_HINT"

private fun unknownRefHint(refValue: String): String =
    "Ref \"$refValue\" is unknown in this conversation; use a ref from an earlier result. $VALID_REFS_HINT"

private fun addressRefHint(refValue: String): String =
    "Ref \"$refValue\" is an address; show_card cannot show an address. $VALID_REFS_HINT"

private fun String?.nonBlankOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
