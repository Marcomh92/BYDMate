package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.capabilities.calendar.CalendarTimeParser
import com.bydmate.app.assistant.capabilities.calendar.eventInstanceKey
import com.bydmate.app.assistant.capabilities.messages.MessageContacts
import com.bydmate.app.assistant.capabilities.messages.MessageProposalKeys
import com.bydmate.app.assistant.capabilities.messages.SendContact
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativeOffer
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.GateDenyReason
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsPort
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkContactKeys
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil

private const val ATTR_EVENT = "event"
private const val PROVENANCE_TOOL = "running_late"
private const val PROVENANCE_MONITOR_BACKEND = "monitor"
private const val PROVENANCE_CONTACTS_BACKEND = "contacts"
private const val MAX_ROUTE_NUMBERS = 5
private const val RECOMPUTE_INTERVAL_MS = 5 * 60_000L
private const val MINUTE_MS = 60_000L

/**
 * Running-late monitor (Section 4.9.3): while the car is on and navigating to an event's
 * location (an upcoming or still-in-progress event), it compares the ETA from the live route
 * facts (or a Routes recompute every five minutes) with the event start. When the lateness
 * passes `proactive_late_min`, it submits a P2 RUNNING_LATE initiative; the initiative engine
 * owns holds, rate limits, expiry, deduplication and "be quiet".
 *
 * When an organizer or attendee resolves to a contact, a `MESSAGE_WRITE` proposal carrying a
 * localized running-late message in the driver's voice language is registered before the
 * initiative is submitted, and the initiative asks the combined question. Otherwise, a contact
 * or a place phone yields the call offer, and no offer is made when neither exists.
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // one monitor: nav, calendar, contacts, message proposal and route cache
class RunningLateMonitor(
    private val settings: AssistantSettings,
    private val initiativeEngine: InitiativeEngine,
    private val feed: CarSignalsFeed,
    private val signals: CarSignalsPort,
    private val calendarService: CalendarService,
    private val navStore: NavigationStateStore,
    private val travelTime: TravelTimePort,
    private val conversationStore: ConversationStore,
    private val linkMessages: LinkMessagesSource,
    private val linkContacts: LinkContactsSource,
    private val contactsPort: ContactsPort? = null,
    private val placeSearch: PlaceSearchPort? = null,
    private val calendarCache: LinkCalendarCache? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val phrases: PhraseCatalog = PhraseCatalog(),
    private val zone: () -> ZoneId = { calendarService.phoneZone() },
    private val navSnapshot: () -> NavGuidanceHub.Snapshot = { NavGuidanceHub.snapshot() },
) {
    private val started = AtomicBoolean(false)
    private val lock = Any()
    private var driveEpoch = 0L
    private val lastAttemptLateBy = mutableMapOf<String, Long>()
    private val recomputedEta = mutableMapOf<String, RecomputeCache>()

    /**
     * Starts collecting car-signal events (drive resets) and signal-feed ticks once; idempotent
     * and non-blocking.
     */
    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { signals.events.collect { onSignalEvent(it) } }
        scope.launch { feed.ticks.collect { onTick(it) } }
    }

    /** Resets per-drive state on car start and car off. */
    suspend fun onSignalEvent(event: CarSignalEvent) {
        when (event) {
            is CarSignalEvent.Start, is CarSignalEvent.Off -> resetDrive()
            is CarSignalEvent.Park, is CarSignalEvent.Arrival -> Unit
        }
    }

    /**
     * Evaluates the active route against the event it goes to when the car is on and
     * navigating: ETA, threshold, local repeat throttle, then the offer and initiative.
     */
    suspend fun onTick(tick: CarSignalsTick) {
        if (!settings.proactiveLate()) return
        val nav = navRouteState(tick, navSnapshot)
        val route = navStore.current()
        if (route == null && nav.destination.isBlank()) return
        if (!isNavigating(nav)) return
        val now = clock()
        val epoch = synchronized(lock) { driveEpoch }
        val evaluationStore = conversationStore.current()?.entityStore ?: EntityStore()
        val events = loadRunningLateEvents(calendarService, calendarCache, settings, now, evaluationStore)
        val event = pickEvent(events, route, nav, now) ?: return
        val eta = resolveEta(event, route, nav, now) ?: return
        val lateBy = eta - event.startMs
        val threshold = settings.proactiveLateMin() * MINUTE_MS
        if (lateBy <= threshold) return
        val key = eventKey(event)
        if (!allowAttempt(key, lateBy, epoch)) return
        val conversation = conversationStore.acquire(markActivity = false)
        val conversationEvent = loadRunningLateEvents(
            calendarService = calendarService,
            cache = calendarCache,
            settings = settings,
            nowMs = now,
            store = conversation.entityStore,
        ).firstOrNull { eventKey(it) == key } ?: run {
            releaseAttempt(key, lateBy, epoch)
            return
        }
        if (!submitLateAlert(conversation, conversationEvent, lateBy, eta, now, epoch)) {
            releaseAttempt(key, lateBy, epoch)
        }
    }

    /**
     * True while the car is on (`driveReady` or `powered`) and navigation is active
     * (`routeActive` or the hub/tick navigation state). A stale route alone never counts.
     */
    private fun isNavigating(nav: NavRouteState): Boolean {
        val current = signals.current()
        if (!current.driveReady && !current.powered) return false
        return current.routeActive || nav.active
    }

    private fun resetDrive() {
        synchronized(lock) {
            driveEpoch += 1
            lastAttemptLateBy.clear()
            recomputedEta.clear()
        }
    }

    private fun allowAttempt(key: String, lateBy: Long, epoch: Long): Boolean {
        return synchronized(lock) {
            if (epoch != driveEpoch) return@synchronized false
            val previous = lastAttemptLateBy[key]
            if (previous != null && lateBy - previous < AssistantBudgets.INITIATIVE_LATE_REPEAT_GROWTH_MS) {
                return@synchronized false
            }
            lastAttemptLateBy[key] = lateBy
            true
        }
    }

    /**
     * Clears an attempt marker when the tick did not reach submit (missing conversation event
     * or a transient gate refusal), so a later tick can retry.
     */
    private fun releaseAttempt(key: String, lateBy: Long, epoch: Long) {
        synchronized(lock) {
            if (epoch != driveEpoch) return
            if (lastAttemptLateBy[key] == lateBy) lastAttemptLateBy.remove(key)
        }
    }

    /**
     * Picks the route's matching event, ignoring events that have ended. A `sourceRef` match
     * wins; otherwise the match nearest to [now] wins (ties favour the upcoming event), so an
     * older same-place event cannot produce a stale alert.
     */
    private fun pickEvent(
        events: List<Entity.Event>,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        now: Long,
    ): Entity.Event? {
        val matching = events.asSequence()
            .filter { isTimedPhysicalEvent(it) }
            .filter { it.startMs in (now - RUNNING_LATE_PAST_WINDOW_MS)..(now + RUNNING_LATE_FUTURE_WINDOW_MS) }
            .filter { !hasEnded(it, now) }
            .filter { routeGoesToEvent(route, nav, it) }
            .toList()
        val sourceRef = route?.sourceRef
        if (!sourceRef.isNullOrBlank()) {
            matching.firstOrNull { eventInstanceKey(it) == sourceRef }?.let { return it }
        }
        return matching.minWithOrNull(
            compareBy<Entity.Event> { abs(it.startMs - now) }
                .thenBy { if (it.startMs >= now) 0 else 1 }
                .thenBy { it.startMs },
        )
    }

    private fun hasEnded(event: Entity.Event, now: Long): Boolean =
        event.endMs?.let { it <= now } == true

    private suspend fun resolveEta(
        event: Entity.Event,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        now: Long,
    ): Long? {
        if (nav.etaSeconds > 0) return now + nav.etaSeconds * 1000L
        return recomputeEta(event, route, nav, now)
    }

    @Suppress("TooGenericExceptionCaught") // a failed Routes estimate leaves the ETA unknown; nav facts may return
    private suspend fun recomputeEta(
        event: Entity.Event,
        route: NavigationStateStore.Route?,
        nav: NavRouteState,
        now: Long,
    ): Long? {
        val key = eventKey(event)
        val stamp = routeStamp(route, nav)
        val cached = synchronized(lock) { recomputedEta[key] }
        if (isFreshRecompute(cached, stamp, now)) return cached?.etaMs
        val lat = event.lat ?: route?.destinationLat
        val lon = event.lon ?: route?.destinationLon
        if (lat == null || lon == null) return null
        val label = event.location?.trim().takeUnless { it.isNullOrEmpty() } ?: event.title
        val outcome = try {
            travelTime.estimate(
                TravelTimeRequest(destination = RouteDestination.Coordinates(lat, lon, label)),
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        val minutes = (outcome as? TravelTimeOutcome.Estimate)?.estimate?.minutes?.takeIf { it > 0 }
        val eta = minutes?.let { now + it * MINUTE_MS }
        synchronized(lock) {
            recomputedEta[key] = RecomputeCache(stamp = stamp, atMs = now, etaMs = eta)
        }
        return eta
    }

    private fun isFreshRecompute(cache: RecomputeCache?, stamp: String, now: Long): Boolean {
        if (cache == null) return false
        if (cache.stamp != stamp) return false
        if (now < cache.atMs) return false
        return now - cache.atMs < RECOMPUTE_INTERVAL_MS
    }

    private fun routeStamp(route: NavigationStateStore.Route?, nav: NavRouteState): String =
        if (route != null) {
            "route:${route.providerId}:${route.startedAtMs}"
        } else {
            "nav:${normalizePlaceText(nav.destination)}"
        }

    /**
     * Builds and submits one late alert. Returns false only when a message-proposal
     * registration was temporarily refused by a visible confirmation surface, so the caller
     * releases its attempt slot and retries on a later tick; otherwise returns true.
     */
    private suspend fun submitLateAlert(
        conversation: Conversation,
        event: Entity.Event,
        lateBy: Long,
        etaMs: Long,
        now: Long,
        epoch: Long,
    ): Boolean {
        val language = settings.voiceLanguage()
        val lateMinutes = ceil(lateBy.toDouble() / MINUTE_MS).toInt().coerceAtLeast(1)
        val alert = phrases.runningLateAlert(language, event.title, lateMinutes)
        val etaClock = CalendarTimeParser.formatClock(etaMs, zone())
        val baseTrigger = "ETA $etaClock, $lateMinutes min after the start."
        val context = LateAlertContext(
            event = event,
            language = language,
            lateBy = lateBy,
            now = now,
            alert = alert,
            baseTrigger = baseTrigger,
        )
        val messageText = phrases.runningLateMessage(language, lateMinutes)
        val offer = resolveOffer(event, conversation.entityStore, messageText)
        val plan = offer.plan
        val registration = plan?.let { registerMessageProposal(conversation, it) }
        if (registration?.retryLater == true) return false
        val registered = registration?.registered
        val initiative = buildLateInitiative(context, offer, plan, registered)
        submitOrAbandonLate(conversation, initiative, registered?.stagedId, epoch)
        return true
    }

    /** Builds the message-proposal initiative when registered, otherwise the call/plain fallback. */
    private suspend fun buildLateInitiative(
        context: LateAlertContext,
        offer: OfferResolution,
        plan: MessageProposalPlan?,
        registered: RegisteredProposal?,
    ): Initiative {
        if (plan != null && registered != null) {
            return buildMessageInitiative(
                event = context.event,
                lateBy = context.lateBy,
                now = context.now,
                language = context.language,
                alert = context.alert,
                baseTrigger = context.baseTrigger,
                context = ProposalContext(plan = plan, registered = registered),
            )
        }
        val callAvailable = plan != null || offer.contactExists || hasPlacePhone(context.event)
        return buildFallbackInitiative(
            event = context.event,
            lateBy = context.lateBy,
            now = context.now,
            language = context.language,
            alert = context.alert,
            baseTrigger = context.baseTrigger,
            offer = offer,
            callAvailable = callAvailable,
        )
    }

    /** Submits [initiative] and abandons its staged proposal when the drive ended or submit failed. */
    private fun submitOrAbandonLate(
        conversation: Conversation,
        initiative: Initiative,
        stagedId: String?,
        epoch: Long,
    ) {
        if (epoch != synchronized(lock) { driveEpoch }) {
            abandonStaged(conversation, stagedId)
            return
        }
        val accepted = initiativeEngine.submit(initiative)
        val driveEnded = epoch != synchronized(lock) { driveEpoch }
        if (driveEnded && accepted) initiativeEngine.cancel(initiative.id, "drive_ended")
        if (!accepted || driveEnded) abandonStaged(conversation, stagedId)
    }

    private fun abandonStaged(conversation: Conversation, stagedId: String?) {
        if (stagedId != null) conversation.gate.registry.abandon(stagedId)
    }

    @Suppress("LongParameterList") // one field per part of the combined late question
    private fun buildMessageInitiative(
        event: Entity.Event,
        lateBy: Long,
        now: Long,
        language: VoiceLanguage,
        alert: String,
        baseTrigger: String,
        context: ProposalContext,
    ): Initiative {
        val registered = context.registered
        val question = phrases.runningLateMessageOffer(language, context.plan.recipientName)
        val description = "${registered.ref} = ${context.plan.description}, " +
            "text in the driver's language: \"${context.plan.messageText}\"."
        return Initiative(
            id = lateInitiativeId(event, now),
            kind = InitiativeKind.RUNNING_LATE,
            text = "$alert $question",
            triggerText = "$baseTrigger $description",
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            offer = InitiativeOffer(question = question, proposalRef = registered.ref),
            createdAtMs = now,
            dedupeKey = eventKey(event),
            lateByMs = lateBy,
        )
    }

    @Suppress("LongParameterList") // one field per part of the call/plain fallback initiative
    private fun buildFallbackInitiative(
        event: Entity.Event,
        lateBy: Long,
        now: Long,
        language: VoiceLanguage,
        alert: String,
        baseTrigger: String,
        offer: OfferResolution,
        callAvailable: Boolean,
    ): Initiative {
        val text: String
        val triggerText: String
        if (callAvailable) {
            text = "$alert ${phrases.runningLateCallOffer(language)}"
            triggerText = if (offer.recipientName != null) {
                "$baseTrigger Offer to call ${offer.recipientName}."
            } else {
                "$baseTrigger Offer to call them."
            }
        } else {
            text = alert
            triggerText = baseTrigger
        }
        return Initiative(
            id = lateInitiativeId(event, now),
            kind = InitiativeKind.RUNNING_LATE,
            text = text,
            triggerText = triggerText,
            triggerAttributes = mapOf(ATTR_EVENT to event.ref.value),
            createdAtMs = now,
            dedupeKey = eventKey(event),
            lateByMs = lateBy,
        )
    }

    private fun lateInitiativeId(event: Entity.Event, now: Long): String =
        "running-late-${eventKey(event)}-$now"

    /**
     * Stages and registers a v3 message-write proposal before the late alert is submitted
     * (AV-17). Registration stamps a provisional presentation turn (the next conversation turn)
     * and a 15 s listening window because SYSTEM delivery runs asynchronously and allocates its
     * own turn id; the P8-U1/P8-U2 delivery seam must re-anchor the proposal to that delivered
     * turn id and the Stage's speech-end question window before a later `confirm` can pass
     * through `ProposalRegistry`. A `CONFIRMATION_VISIBLE` denial is transient and returns
     * `retryLater` so the caller can retry without consuming its attempt slot.
     */
    private fun registerMessageProposal(
        conversation: Conversation,
        plan: MessageProposalPlan,
    ): ProposalRegistration {
        val gate = conversation.gate
        val upcomingTurnId = conversation.nextTurnId + 1
        val gateContext = GateContext(origin = ActionOrigin.CARD_ACTION, turnId = upcomingTurnId)
        val staged = when (
            val decision = gate.check(
                SensitiveActionKind.MESSAGE_WRITE,
                ActionTarget.MessageWrite(plan.targetKey),
                gateContext,
            )
        ) {
            is GateDecision.ConfirmationRequired -> decision.proposal
            is GateDecision.Denied -> return ProposalRegistration(
                retryLater = decision.reason == GateDenyReason.CONFIRMATION_VISIBLE,
            )
            else -> return ProposalRegistration()
        }
        val registered = gate.registry.register(staged, plan.summary, plan.argumentsJson) ?: run {
            gate.registry.abandon(staged.id)
            return ProposalRegistration()
        }
        val ref = registered.ref ?: run {
            gate.registry.abandon(staged.id)
            return ProposalRegistration()
        }
        return ProposalRegistration(RegisteredProposal(stagedId = staged.id, ref = ref))
    }

    private suspend fun resolveOffer(
        event: Entity.Event,
        store: EntityStore,
        messageText: String,
    ): OfferResolution {
        val people = peopleOf(event)
        var contactExists = false
        var firstContactName: String? = null
        var chosen: OfferResolution? = null
        var index = 0
        while (index < people.size && chosen == null) {
            val resolved = resolvePersonOffer(people[index], store, messageText)
            if (resolved != null) {
                contactExists = true
                if (firstContactName == null) firstContactName = resolved.contactName
                if (resolved.plan != null) {
                    chosen = OfferResolution(
                        plan = resolved.plan,
                        recipientName = resolved.contactName,
                        contactExists = true,
                    )
                }
            }
            index += 1
        }
        return chosen ?: OfferResolution(plan = null, recipientName = firstContactName, contactExists = contactExists)
    }

    /** Resolves one organizer or attendee to a safe recipient name and optional message plan. */
    private suspend fun resolvePersonOffer(
        person: EventPerson,
        store: EntityStore,
        messageText: String,
    ): ResolvedOffer? {
        val contact = resolvePerson(person, store) ?: return null
        val safeName = ContextSanitizer.name(contact.name)
            .ifBlank { ContextSanitizer.name(person.name) }
            .ifBlank { "?" }
        val plan = buildMessagePlan(contact, safeName, messageText)
            ?: return ResolvedOffer(contactName = safeName, plan = null)
        val ensured = ensureContactEntity(contact, store)
        return ResolvedOffer(
            contactName = safeName,
            plan = withRecipientRef(plan, ensured.ref?.ref?.value),
        )
    }

    private fun peopleOf(event: Entity.Event): List<EventPerson> = buildList {
        if (!event.organizerIsDriver) {
            val name = event.organizerName?.trim().orEmpty()
            if (name.isNotEmpty() || event.organizerContactRef != null) {
                add(EventPerson(name, event.organizerContactRef))
            }
        }
        event.attendees.forEach { attendee ->
            val name = attendee.name.trim()
            if (name.isNotEmpty() || attendee.contactRef != null) {
                add(EventPerson(name, attendee.contactRef))
            }
        }
    }

    private suspend fun resolvePerson(person: EventPerson, store: EntityStore): SendContact? {
        person.contactRef?.let { store.contact(it) }?.let { return mergedEntityContact(it) }
        if (person.name.isBlank()) return null
        resolveByLocalStore(person.name, store)?.let { return it }
        resolveByLinkLookup(person.name)?.let { return it }
        return resolveByHeadUnit(person.name, store)
    }

    private fun mergedEntityContact(contact: Entity.Contact): SendContact {
        val base = MessageContacts.fromEntity(contact)
        val contactId = contact.lookupKey?.let { LinkContactKeys.contactIdOf(it) } ?: return base
        val remembered = linkContacts.rememberedContact(contactId) ?: return base
        return MessageContacts.merge(base, MessageContacts.fromPhone(remembered))
    }

    private fun resolveByLocalStore(name: String, store: EntityStore): SendContact? {
        val candidates = store.all()
            .filterIsInstance<Entity.Contact>()
            .filter { MessageContacts.matchesName(name, it.name) }
        val exact = candidates.filter { it.name.trim().equals(name.trim(), ignoreCase = true) }
        val chosen = when {
            exact.size == 1 -> exact.first()
            exact.isEmpty() && candidates.size == 1 -> candidates.first()
            else -> return null
        }
        return mergedEntityContact(chosen)
    }

    @Suppress("TooGenericExceptionCaught") // a failed link lookup falls through to the other contact layers
    private suspend fun resolveByLinkLookup(name: String): SendContact? {
        val result = try {
            linkContacts.lookupByName(name, MAX_ROUTE_NUMBERS)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val contacts = (result as? LinkResult.Ok)?.value ?: return null
        val matching = contacts.filter { MessageContacts.matchesName(name, it.name) }
        val exact = matching.filter { it.name.trim().equals(name.trim(), ignoreCase = true) }
        val chosen = when {
            exact.size == 1 -> exact.first()
            exact.isEmpty() && matching.size == 1 -> matching.first()
            else -> return null
        }
        return MessageContacts.fromPhone(chosen)
    }

    @Suppress("TooGenericExceptionCaught") // a failed head-unit lookup yields no contact offer
    private suspend fun resolveByHeadUnit(name: String, store: EntityStore): SendContact? {
        val port = contactsPort ?: return null
        val outcome = try {
            port.search(name, MAX_ROUTE_NUMBERS)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val matches = (outcome as? ContactSearchOutcome.Matches)?.matches ?: return null
        val matching = matches.filter { MessageContacts.matchesName(name, it.name) }
        val exact = matching.filter { it.name.trim().equals(name.trim(), ignoreCase = true) }
        val chosen = when {
            exact.size == 1 -> exact.first()
            exact.isEmpty() && matching.size == 1 -> matching.first()
            else -> return null
        }
        val details = try {
            port.details(chosen.providerId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val record = (details as? ContactDetailsOutcome.Found)?.contact ?: return null
        val existing = store.contactByLookupKey(record.providerId)
        // Persisted by ensureContactEntity only once a message plan exists, so no stray c<n>
        // entity is left in the conversation for an offer that ends up as a call or plain alert.
        val entity = existing ?: Entity.Contact(
            ref = store.allocate(EntityKind.CONTACT),
            level = EntityLevel.SUMMARY,
            provenance = Provenance(PROVENANCE_TOOL, PROVENANCE_CONTACTS_BACKEND, 0L),
            name = ContextSanitizer.name(record.name.ifBlank { chosen.name }).ifBlank { "?" },
            lookupKey = record.providerId,
            numbers = record.numbers,
        )
        return MessageContacts.fromEntity(entity)
    }

    private fun ensureContactEntity(contact: SendContact, store: EntityStore): SendContact {
        contact.ref?.let { existing ->
            if (store.contact(existing.ref) == null) store.put(existing)
            return contact
        }
        val lookupKey = contact.lookupKey
        val existing = lookupKey?.let { store.contactByLookupKey(it) }
        if (existing != null) return contact.copy(ref = existing)
        val ref = store.allocate(EntityKind.CONTACT)
        val entity = Entity.Contact(
            ref = ref,
            level = EntityLevel.SUMMARY,
            provenance = Provenance(PROVENANCE_TOOL, PROVENANCE_MONITOR_BACKEND, 0L),
            name = ContextSanitizer.name(contact.name).ifBlank { "?" },
            lookupKey = lookupKey,
            numbers = contact.numbers.map { it.entity },
        )
        store.put(entity)
        return contact.copy(ref = entity)
    }

    /** Adds the persisted recipient ref to a plan description built before the entity existed. */
    private fun withRecipientRef(plan: MessageProposalPlan, refValue: String?): MessageProposalPlan {
        if (refValue == null) return plan
        val suffix = " ($refValue)"
        if (plan.description.contains(suffix)) return plan
        val prefix = "message to ${plan.recipientName}"
        if (!plan.description.startsWith(prefix)) return plan
        val tail = plan.description.removePrefix(prefix)
        return plan.copy(description = "$prefix$suffix$tail")
    }

    @Suppress("TooGenericExceptionCaught") // a failed route lookup yields no message plan
    private suspend fun buildMessagePlan(
        contact: SendContact,
        safeName: String,
        messageText: String,
    ): MessageProposalPlan? {
        val numbers = contact.numbers.map { it.raw.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_ROUTE_NUMBERS)
        val name = contact.name.trim().takeIf { it.isNotEmpty() }
        val response = if (name == null && numbers.isEmpty()) {
            null
        } else {
            try {
                linkMessages.routes(name = name, numbers = numbers.takeIf { it.isNotEmpty() })
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return null
            }
        }
        val routes = when (response) {
            null -> return null
            is LinkResult.Ok -> response.value
            is LinkResult.Err -> return null
        }
        val chosen = routes.sortedBy { it.ageMin }.firstOrNull()
        if (chosen != null) return buildRoutePlan(contact, safeName, messageText, chosen)
        if (!settings.messagesSmsFallback()) return null
        return buildSmsPlan(contact, safeName, messageText)
    }

    private fun buildRoutePlan(
        contact: SendContact,
        safeName: String,
        messageText: String,
        route: PhoneRoute,
    ): MessageProposalPlan {
        val appLabel = ContextSanitizer.name(route.appLabel.ifBlank { route.app }).ifBlank { "Chat" }
        val routeName = routeName(route, appLabel)
        val summary = "Message to $safeName via $appLabel"
        val arguments = linkedMapOf<String, Any?>(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_NEW,
            ProposalArguments.RECIPIENT to safeName,
            ProposalArguments.APP to appLabel,
            ProposalArguments.TEXT to messageText,
            MessageProposalKeys.ROUTE to routeName,
            MessageProposalKeys.THREAD_ID to route.threadId,
            MessageProposalKeys.AGE_MIN to route.ageMin,
            MessageProposalKeys.NAME to safeName,
        )
        val ref = contact.ref?.ref?.value
        val description = "message to $safeName${ref?.let { " ($it)" }.orEmpty()} via $appLabel"
        return MessageProposalPlan(
            targetKey = "route:${route.threadId}",
            summary = summary,
            argumentsJson = encodeArguments(arguments),
            description = description,
            recipientName = safeName,
            messageText = messageText,
        )
    }

    private fun buildSmsPlan(
        contact: SendContact,
        safeName: String,
        messageText: String,
    ): MessageProposalPlan? {
        val numbers = MessageContacts.smsNumbers(contact)
        if (numbers.size != 1) return null
        val number = numbers.first()
        val summary = "Message to $safeName as a text message"
        val arguments = linkedMapOf<String, Any?>(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_NEW,
            ProposalArguments.RECIPIENT to safeName,
            ProposalArguments.APP to ProposalArguments.APP_SMS,
            ProposalArguments.TEXT to messageText,
            MessageProposalKeys.ROUTE to MessageProposalKeys.ROUTE_SMS,
            MessageProposalKeys.NUMBER to number.raw,
            MessageProposalKeys.NAME to safeName,
        )
        val ref = contact.ref?.ref?.value
        val description = "message to $safeName${ref?.let { " ($it)" }.orEmpty()} as a text message"
        return MessageProposalPlan(
            targetKey = "sms:${number.key}",
            summary = summary,
            argumentsJson = encodeArguments(arguments),
            description = description,
            recipientName = safeName,
            messageText = messageText,
        )
    }

    private fun routeName(route: PhoneRoute, appLabel: String): String {
        val base = slug(appLabel).ifEmpty { slug(route.app).ifEmpty { "chat" } }
        return when (route.kind) {
            PhoneRouteKind.SAVED -> "${base}_saved_link"
            PhoneRouteKind.ACTIVE -> "${base}_active"
            PhoneRouteKind.OTHER -> "${base}_route"
        }
    }

    private fun slug(text: String): String =
        text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun encodeArguments(arguments: Map<String, Any?>): String = JSONObject().apply {
        arguments.forEach { (key, value) -> if (value != null) put(key, value) }
    }.toString()

    @Suppress("TooGenericExceptionCaught") // a failed place lookup means no place phone was found
    private suspend fun hasPlacePhone(event: Entity.Event): Boolean {
        val port = placeSearch ?: return false
        val location = event.location?.trim().orEmpty()
        if (location.isEmpty()) return false
        return try {
            findPlacePhone(port, location)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun findPlacePhone(port: PlaceSearchPort, location: String): Boolean {
        val outcome = port.search(
            PlaceSearchRequest(query = location, near = PlaceNear.HERE, limit = 1),
        )
        val place = (outcome as? PlaceSearchOutcome.Matches)?.places?.firstOrNull() ?: return false
        if (!place.phone.isNullOrBlank()) return true
        val providerId = place.providerId ?: return false
        val details = port.details(
            PlaceDetailsRequest(
                providerId = providerId,
                name = place.name,
                address = place.address,
                lat = place.lat,
                lon = place.lon,
            ),
        )
        return (details as? PlaceDetailsOutcome.Found)?.place?.phone?.isNotBlank() == true
    }

    private data class EventPerson(val name: String, val contactRef: EntityRef?)

    private data class ResolvedOffer(
        val contactName: String,
        val plan: MessageProposalPlan?,
    )

    private data class LateAlertContext(
        val event: Entity.Event,
        val language: VoiceLanguage,
        val lateBy: Long,
        val now: Long,
        val alert: String,
        val baseTrigger: String,
    )

    private data class OfferResolution(
        val plan: MessageProposalPlan?,
        val recipientName: String?,
        val contactExists: Boolean,
    )

    private data class MessageProposalPlan(
        val targetKey: String,
        val summary: String,
        val argumentsJson: String,
        val description: String,
        val recipientName: String,
        val messageText: String,
    )

    private data class RegisteredProposal(val stagedId: String, val ref: String)

    /** Outcome of [registerMessageProposal]; [retryLater] marks a transient visible-confirmation refusal. */
    private data class ProposalRegistration(
        val registered: RegisteredProposal? = null,
        val retryLater: Boolean = false,
    )

    private data class ProposalContext(
        val plan: MessageProposalPlan,
        val registered: RegisteredProposal,
    )

    private data class RecomputeCache(
        val stamp: String,
        val atMs: Long,
        val etaMs: Long?,
    )
}
