package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ScreenState
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.core.VisibleOption
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef

/**
 * Fake [ScreenState] for assistant v2 tests (P1-T0 kit): the single visible card, its visible
 * list ordinal -> ref map, and the model-facing transition events production would queue.
 *
 * Tests drive it directly: [show] a card (helpers [showEntity], [showList], [showInfo],
 * [showConfirmation] assign deterministic card ids `k1`, `k2`, ... unless an id is given),
 * then close/expire it with the helpers, each of which also queues the exact
 * [ConversationEvents] line the Stage would emit (AV-03). [drainEvents] returns and clears the
 * queue, matching the port contract ConversationStore relies on.
 *
 * [isIdleExpirySuspended] and [visibleListOrdinals] intentionally keep the port's default
 * derivations from [visibleCard], so tests exercise the same logic production gets.
 *
 * Event timestamps come from the shared [FakeClock] when one is supplied; without one they use
 * the wall clock, like production defaults. Thread-safe: Stage callbacks and test coroutines
 * may touch the screen from different threads.
 */
@Suppress("TooManyFunctions") // one helper per card kind and per transition
class FakeScreen(private val clock: FakeClock? = null) : ScreenState {

    private val lock = Any()
    private var visible: VisibleCard? = null
    private val pendingEvents = ArrayList<ConversationEvent>()
    private val shownHistory = ArrayList<VisibleCard>()
    private var nextCardNumber = 1

    /** The card currently visible, or null when the screen is clear. */
    override fun visibleCard(): VisibleCard? = synchronized(lock) { visible }

    /** Returns and clears every queued transition event, oldest first. */
    override fun drainEvents(): List<ConversationEvent> = synchronized(lock) {
        val drained = pendingEvents.toList()
        pendingEvents.clear()
        drained
    }

    /** Events queued but not yet drained (peek; unlike [drainEvents] this keeps them). */
    val queuedEvents: List<ConversationEvent>
        get() = synchronized(lock) { pendingEvents.toList() }

    /** Every card ever shown, in show order, including ones already hidden. */
    val shownCards: List<VisibleCard>
        get() = synchronized(lock) { shownHistory.toList() }

    /** True when no card is visible. */
    fun isClear(): Boolean = visibleCard() == null

    /**
     * Shows [card], replacing whatever is visible (one visible card at a time, Section 4.10).
     * Showing the same instance again is allowed and records a second history entry.
     */
    fun show(card: VisibleCard): VisibleCard = synchronized(lock) {
        visible = card
        shownHistory += card
        card
    }

    /** Shows an entity card for [ref]; assigns the next deterministic card id unless [id] is given. */
    fun showEntity(
        ref: EntityRef,
        title: String? = null,
        id: String? = null,
    ): VisibleCard = show(
        VisibleCard(id = id ?: nextCardId(), kind = VisibleCardKind.ENTITY, title = title, ref = ref),
    )

    /**
     * Shows a list card whose rows are [refs] (labels default to the ref value) or plain
     * [optionLabels]. Ordinals are 1-based in row order, so `visibleListOrdinals()` maps
     * `1 -> refs[0]`, `2 -> refs[1]`, ... exactly as `<context screen>` renders them.
     */
    fun showList(
        refs: List<EntityRef> = emptyList(),
        optionLabels: List<String> = emptyList(),
        labels: Map<EntityRef, String> = emptyMap(),
        title: String? = null,
        id: String? = null,
    ): VisibleCard {
        require(refs.isEmpty() || optionLabels.isEmpty()) {
            "A list card carries refs or plain option labels, not both"
        }
        val seen = HashSet<EntityRef>()
        require(refs.all(seen::add)) { "A list card cannot repeat a ref: $refs" }
        val options = ArrayList<VisibleOption>()
        refs.forEachIndexed { index, ref ->
            options += VisibleOption(
                ordinal = index + 1,
                label = labels[ref] ?: ref.value,
                ref = ref,
            )
        }
        optionLabels.forEachIndexed { index, label ->
            options += VisibleOption(ordinal = index + 1, label = label)
        }
        return show(
            VisibleCard(
                id = id ?: nextCardId(),
                kind = VisibleCardKind.LIST,
                title = title,
                options = options,
            ),
        )
    }

    /** Shows a composed info card. */
    fun showInfo(title: String? = null, id: String? = null): VisibleCard = show(
        VisibleCard(id = id ?: nextCardId(), kind = VisibleCardKind.INFO, title = title),
    )

    /**
     * Shows a confirmation card. [options] are its number buttons; each may carry the target
     * [ref] a button would confirm, mirroring the gate's choose-number card.
     */
    fun showConfirmation(
        title: String? = null,
        options: List<VisibleOption> = emptyList(),
        id: String? = null,
    ): VisibleCard = show(
        VisibleCard(
            id = id ?: nextCardId(),
            kind = VisibleCardKind.CONFIRMATION,
            title = title,
            options = options,
        ),
    )

    /** Hides the visible card without queueing an event (a plain test reset). */
    fun clear() {
        synchronized(lock) { visible = null }
    }

    /**
     * Closes the visible card as if the driver dismissed it: queues
     * `card kN (<kind>) closed by the driver`. Returns the closed card, or null when clear.
     */
    fun closeByDriver(): VisibleCard? {
        val closed = takeVisible() ?: return null
        queueEvent(ConversationEvents.cardClosedByDriver(closed.id, closed))
        return closed
    }

    /**
     * Expires the visible list/confirmation unanswered: queues
     * `card kN (<kind>) expired unanswered`. Returns the expired card, or null when clear.
     */
    fun expireVisible(): VisibleCard? {
        val closed = takeVisible() ?: return null
        queueEvent(ConversationEvents.cardExpired(closed.id, closed.kind))
        return closed
    }

    /**
     * Closes the visible card because the voice session ended: queues
     * `card kN (<kind>) closed: voice session ended`. Returns the closed card, or null when clear.
     */
    fun closeForSessionEnd(): VisibleCard? {
        val closed = takeVisible() ?: return null
        queueEvent(ConversationEvents.cardClosedSessionEnd(closed.id, closed.kind))
        return closed
    }

    /**
     * Queues a confirmation outcome line (`confirmation for <action> <name> cancelled/expired`,
     * Section 4.9) and hides the visible card when it is the confirmation being resolved.
     */
    fun resolveConfirmation(action: String, name: String, expired: Boolean): VisibleCard? {
        val closed = takeVisible()
        queueEvent(ConversationEvents.confirmationClosed(action, name, expired))
        return closed
    }

    /** Queues a raw model-facing [text] event stamped with the fake/wall clock. */
    fun queueEvent(text: String, atMs: Long = nowMs()): ConversationEvent {
        val event = ConversationEvent(text = text, atMs = atMs)
        synchronized(lock) { pendingEvents += event }
        return event
    }

    /** The next deterministic card id (`k1`, `k2`, ...); explicit ids do not advance this counter. */
    fun nextCardId(): String = synchronized(lock) { "k${nextCardNumber++}" }

    /** Resets the screen, queued events, history and the card-id counter. */
    fun reset() {
        synchronized(lock) {
            visible = null
            pendingEvents.clear()
            shownHistory.clear()
            nextCardNumber = 1
        }
    }

    private fun takeVisible(): VisibleCard? = synchronized(lock) {
        val current = visible
        visible = null
        current
    }

    private fun nowMs(): Long = clock?.nowMs() ?: System.currentTimeMillis()

    companion object {
        /** Builds a place ref (`p<n>`) for list/entity fixtures. */
        fun placeRef(ordinal: Int): EntityRef = EntityRef.of(EntityKind.PLACE, ordinal)

        /** Builds a contact ref (`c<n>`) for list/entity fixtures. */
        fun contactRef(ordinal: Int): EntityRef = EntityRef.of(EntityKind.CONTACT, ordinal)

        /** Builds an address ref (`a<n>`) for list/entity fixtures. */
        fun addressRef(ordinal: Int): EntityRef = EntityRef.of(EntityKind.ADDRESS, ordinal)

        /** Builds a weather ref (`w<n>`) for list/entity fixtures. */
        fun weatherRef(ordinal: Int): EntityRef = EntityRef.of(EntityKind.WEATHER, ordinal)

        /** The reserved route pseudo-ref for route entity cards. */
        val routeRef: EntityRef = EntityRef.ROUTE
    }
}
