package com.bydmate.app.agent.cards

import android.util.Log
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.choice.ChoiceSurfaceArbiter
import com.bydmate.app.data.automation.ConfirmOverlayManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single-foreground coordinator for assistant cards, choice lists and confirmation overlays.
 *
 * Only one foreground surface owns the driver's attention at a time with priority
 * `CONFIRM > CHOICE > CARD_ACTIONABLE > CARD_INFO`. A card requested while a choice list or a
 * confirmation is foreground is queued FIFO without an artificial cap; a card requested while a
 * card is visible replaces it as before; a choice request preempts a visible card by requeuing it
 * in front of the queue. Choices themselves are never queued. [ConfirmOverlayManager] keeps its
 * own FIFO queue and is consulted only through its visibility/foreground/release hooks — its
 * pending confirmations are not moved into this broker.
 *
 * Queued cards acquire an unbounded `card-queue:<cardId>` lease at acceptance and are checked for
 * live pending-call refs before display. Draining acquires the next actionable card's
 * `card:<cardId>` lease (inside the card presenter's `show`) before releasing its queue lease; a
 * queued informational card keeps its `card-queue:<cardId>` lease until it leaves the screen.
 * Cards held for speech start already hold the same queue lease from acceptance and are released
 * into the normal show/replace-or-queue path in acceptance order; held entries share the pending
 * ref exemption and drop their refs when discarded. Queued call refs are exempt from another
 * card's pending-call clearing. Presenter calls run outside this broker's lock. Automation-origin
 * calls never queue or show a surface.
 */
@Suppress("TooManyFunctions") // single foreground state machine, queue and lease hand-off
@Singleton
class CardSurfaceArbiter @Inject constructor(
    private val lease: SessionSurfaceLease,
    private val placeCalls: PlaceCallDispatcher,
    private val contactCalls: ContactCallDispatcher,
) : ChoiceSurfaceArbiter {
    private val lock = Any()
    private var choiceForegroundId: String? = null
    private var visible: VisibleCard? = null
    private val queue = ArrayDeque<QueuedCard>()
    private val held = ArrayList<HeldCard>()
    private var showing = false
    private val protectedPlaceRefs = LinkedHashSet<String>()
    private val protectedContactRefs = LinkedHashSet<String>()

    private data class CallRefs(
        val place: Set<String> = emptySet(),
        val contact: Set<String> = emptySet(),
    ) {
        val all: Set<String> get() = place + contact
    }

    private class QueuedCard(
        val card: AssistantCard,
        val presenter: CardPresenter,
        val callRefs: CallRefs,
        val queueToken: SessionSurfaceLease.Token?,
    )

    private class HeldCard(
        val card: AssistantCard,
        val presenter: CardPresenter,
        val callRefs: CallRefs,
        val holdId: Long,
        val acceptedEpoch: Long,
        val queueToken: SessionSurfaceLease.Token?,
    )

    private class VisibleCard(
        val card: AssistantCard,
        val presenter: CardPresenter,
        val callRefs: CallRefs,
        /** A queued informational card keeps its queue lease until it leaves the screen. */
        val retainedQueueToken: SessionSurfaceLease.Token?,
    )

    private class DrainEntry(val card: QueuedCard, val refsLive: Boolean)

    private class QueuedShowOutcome(
        val hide: Boolean = false,
        val drop: Boolean = false,
        val releaseQueue: Boolean = false,
    )

    init {
        // ConfirmOverlayManager owns its own FIFO; these hooks only requeue/hide a visible card
        // when a confirmation takes the foreground and drain queued cards when it releases it.
        // The listeners are overwritten by the newest broker, which is the production singleton
        // (and isolated unit tests call ConfirmOverlayManager.clearSurfaceListeners() when done).
        ConfirmOverlayManager.setForegroundListener { onConfirmForeground() }
        ConfirmOverlayManager.setReleaseListener { drain() }
    }

    /**
     * True when a card presenter may attach a foreground card right now: no live choice session
     * and no visible/pending confirmation overlay. A visible card may be replaced.
     */
    fun canShow(): Boolean {
        val confirmVisible = ConfirmOverlayManager.hasVisible()
        return synchronized(lock) { choiceForegroundId == null && !confirmVisible }
    }

    /**
     * Publishes [card] through [presenter]. Returns [CardDisposition.SHOWN] after a successful
     * synchronous presentation, [CardDisposition.QUEUED] when a higher-priority foreground surface
     * owns the screen, [CardDisposition.UNAVAILABLE] when the turn is automation-origin or the
     * presenter cannot draw right now, or [CardDisposition.FAILED] when the presenter could not
     * show it. Presenter calls run outside the broker lock.
     */
    fun publishCard(presenter: CardPresenter, card: AssistantCard): CardDisposition {
        if (!lease.allowsAcquire()) return CardDisposition.UNAVAILABLE
        if (!presenterAvailable(presenter)) return CardDisposition.UNAVAILABLE
        return showOrQueue(presenter, card, callRefsOf(card), providedToken = null)
    }

    /**
     * Reserves a speech-delayed card at acceptance: validates the lease/presenter, takes the same
     * unbounded queue lease a queued card owns, and returns [CardDisposition.DEFERRED] without
     * touching the screen. Later [releaseHeld] moves accepted entries into the normal show or
     * queue path; [discardHeld] drops them and clears their pending-call refs.
     */
    internal fun holdCard(
        presenter: CardPresenter,
        card: AssistantCard,
        holdId: Long,
        acceptedEpoch: Long,
    ): CardDisposition {
        if (!lease.allowsAcquire()) return CardDisposition.UNAVAILABLE
        if (!presenterAvailable(presenter)) return CardDisposition.UNAVAILABLE
        val refs = callRefsOf(card)
        val token = lease.acquire(QUEUE_SURFACE_PREFIX + card.cardId)
        synchronized(lock) {
            held += HeldCard(card, presenter, refs, holdId, acceptedEpoch, token)
        }
        return CardDisposition.DEFERRED
    }

    /** Releases held entries of [holdId] accepted before [upToEpoch], in acceptance order. */
    internal fun releaseHeld(holdId: Long, upToEpoch: Long) {
        val entries = synchronized(lock) {
            removeHeldLocked(holdId) { it.acceptedEpoch < upToEpoch }
        }
        for (entry in entries) releaseHeldEntry(entry)
    }

    /** Drops every held entry of [holdId], releasing leases and clearing held call refs. */
    internal fun discardHeld(holdId: Long) {
        val entries = synchronized(lock) {
            removeHeldLocked(holdId) { true }
        }
        for (entry in entries) dropHeldEntry(entry)
    }

    private fun removeHeldLocked(
        holdId: Long,
        shouldRemove: (HeldCard) -> Boolean,
    ): List<HeldCard> {
        val removed = ArrayList<HeldCard>()
        val iterator = held.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.holdId == holdId && shouldRemove(entry)) {
                iterator.remove()
                removed += entry
            }
        }
        return removed
    }

    private fun releaseHeldEntry(entry: HeldCard) {
        if (!lease.allowsAcquire() || !refsLive(entry.callRefs) || !presenterAvailable(entry.presenter)) {
            dropHeldEntry(entry)
            return
        }
        val disposition = showOrQueue(entry.presenter, entry.card, entry.callRefs, entry.queueToken)
        if (disposition == CardDisposition.FAILED) dropDeadRefs(entry.callRefs)
    }

    private fun dropHeldEntry(entry: HeldCard) {
        entry.queueToken?.release()
        dropDeadRefs(entry.callRefs)
    }

    /**
     * Shared show-or-queue path for immediate and previously held cards. [providedToken] is an
     * already-owned queue lease from a held entry; it is reused for queueing, kept as the retained
     * lease of a shown informational card, or released once an actionable card has attached (the
     * presenter acquires its visible `card:<id>` lease inside show).
     */
    private fun showOrQueue(
        presenter: CardPresenter,
        card: AssistantCard,
        refs: CallRefs,
        providedToken: SessionSurfaceLease.Token?,
    ): CardDisposition {
        val mustQueue = synchronized(lock) {
            if (isBlockedLocked() || showing) {
                val token = providedToken ?: lease.acquire(QUEUE_SURFACE_PREFIX + card.cardId)
                queue.addLast(QueuedCard(card, presenter, refs, token))
                true
            } else {
                showing = true
                false
            }
        }
        if (mustQueue) return CardDisposition.QUEUED
        val shown = safeShow(presenter, card)
        val tokensToRelease = ArrayList<SessionSurfaceLease.Token>()
        val request = ShowRequest(presenter, card, refs, providedToken)
        val resolution = synchronized(lock) {
            showing = false
            resolvePresentedLocked(request, shown, tokensToRelease)
        }
        tokensToRelease.forEach(SessionSurfaceLease.Token::release)
        if (resolution.hideCard) hideCardOnPresenter(presenter, card.cardId)
        if (resolution.disposition == CardDisposition.SHOWN) return CardDisposition.SHOWN
        drain()
        return resolution.disposition
    }

    private class ShowResolution(
        val disposition: CardDisposition,
        val hideCard: Boolean = false,
    )

    private class ShowRequest(
        val presenter: CardPresenter,
        val card: AssistantCard,
        val refs: CallRefs,
        val providedToken: SessionSurfaceLease.Token?,
    )

    /**
     * Classifies the post-show outcome under the lock; appends tokens whose release must happen
     * outside the lock (a replaced retained token or an unused provided queue token).
     */
    private fun resolvePresentedLocked(
        request: ShowRequest,
        shown: Boolean,
        tokensToRelease: MutableList<SessionSurfaceLease.Token>,
    ): ShowResolution {
        val presenter = request.presenter
        val card = request.card
        val refs = request.refs
        val providedToken = request.providedToken
        val blockedNow = isBlockedLocked()
        if (shown && !blockedNow) {
            visible?.retainedQueueToken?.let(tokensToRelease::add)
            val retained = providedToken?.takeIf { card.actions.isEmpty() }
            if (providedToken != null && card.actions.isNotEmpty()) tokensToRelease += providedToken
            visible = VisibleCard(card, presenter, refs, retainedQueueToken = retained)
            return ShowResolution(CardDisposition.SHOWN)
        }
        if (shown) {
            // A higher-priority surface took the foreground while the card was attaching:
            // keep it queued and take it back off screen instead of owning two surfaces.
            visible?.retainedQueueToken?.let(tokensToRelease::add)
            visible = null
            val token = providedToken ?: lease.acquire(QUEUE_SURFACE_PREFIX + card.cardId)
            queue.addLast(QueuedCard(card, presenter, refs, token))
            return ShowResolution(CardDisposition.QUEUED, hideCard = true)
        }
        if (blockedNow) {
            val token = providedToken ?: lease.acquire(QUEUE_SURFACE_PREFIX + card.cardId)
            queue.addLast(QueuedCard(card, presenter, refs, token))
            return ShowResolution(CardDisposition.QUEUED)
        }
        if (providedToken != null) tokensToRelease += providedToken
        return ShowResolution(CardDisposition.FAILED)
    }

    /**
     * Gives a choice presentation priority over a visible card. The visible card is requeued in
     * front of earlier queued cards and dismissed (with its pending-call state kept) before the
     * choice overlay is shown. Returns whether the choice may be presented on screen; when a
     * confirmation overlay is still visible the choice session stays spoken-only (choices are
     * never queued).
     */
    override fun beginChoicePresentation(choiceId: String): Boolean {
        if (!lease.allowsAcquire()) return false
        val confirmVisible = ConfirmOverlayManager.hasVisible()
        var hidden: VisibleCard? = null
        synchronized(lock) {
            choiceForegroundId = choiceId
            hidden = requeueVisibleLocked()
        }
        hidden?.let { hideCardOnPresenter(it.presenter, it.card.cardId) }
        return !confirmVisible
    }

    /**
     * Called by [ConfirmOverlayManager] when a confirmation is accepted while a card may be
     * visible: requeues the visible card in front of the queue and takes it off screen so the
     * confirmation is the single foreground surface (its own FIFO stays outside this broker).
     */
    fun onConfirmForeground() {
        if (!lease.allowsAcquire()) return
        var hidden: VisibleCard? = null
        synchronized(lock) {
            hidden = requeueVisibleLocked()
        }
        hidden?.let { hideCardOnPresenter(it.presenter, it.card.cardId) }
    }

    /** Ends the choice foreground owned by [choiceId] (selection, cancel, expiry, replacement). */
    override fun onChoiceEnded(choiceId: String) {
        val ended = synchronized(lock) {
            if (choiceForegroundId != choiceId) return@synchronized false
            choiceForegroundId = null
            true
        }
        if (ended) drain()
    }

    /**
     * Called by the card presenter when [cardId] leaves the screen (close, action, timeout,
     * geometry loss or attach failure). Releases an informational queued card's retained lease
     * and drains the next queued card when the foreground is free.
     */
    fun onCardDismissed(cardId: String) {
        var retained: SessionSurfaceLease.Token? = null
        synchronized(lock) {
            val current = visible
            if (current != null && current.card.cardId == cardId) {
                retained = current.retainedQueueToken
                visible = null
            }
        }
        retained?.release()
        drain()
    }

    /**
     * Call refs that must survive an incoming card's replacement clear: the incoming card's own
     * call refs, every queued card's call refs and any user-action ref currently being consumed.
     */
    internal fun exemptRefsForIncoming(card: AssistantCard): Set<String> = synchronized(lock) {
        pruneProtectedRefsLocked()
        buildSet {
            addAll(callRefsOf(card).all)
            queue.forEach { addAll(it.callRefs.all) }
            held.forEach { addAll(it.callRefs.all) }
            addAll(protectedPlaceRefs)
            addAll(protectedContactRefs)
        }
    }

    /** Queued/action call refs exempt from a non-Call card action's pending clear. */
    internal fun exemptQueuedRefs(): Set<String> = synchronized(lock) {
        pruneProtectedRefsLocked()
        buildSet {
            queue.forEach { addAll(it.callRefs.all) }
            held.forEach { addAll(it.callRefs.all) }
            addAll(protectedPlaceRefs)
            addAll(protectedContactRefs)
        }
    }

    /** Protects a place Call button's ref while its tap action is being consumed. */
    internal fun protectCallRef(action: CardAction) {
        when (action) {
            is CardAction.Call -> synchronized(lock) { protectedPlaceRefs += action.placeRef }
            is CardAction.CallContact -> synchronized(lock) { protectedContactRefs += action.contactRef }
            else -> Unit
        }
    }

    private fun drain() {
        if (!lease.allowsAcquire()) return
        var keepDraining = true
        while (keepDraining) {
            keepDraining = drainNext()
        }
    }

    private fun pickQueuedForDrain(): DrainEntry? = synchronized(lock) {
        if (isBlockedLocked() || visible != null || showing) return@synchronized null
        val head = queue.firstOrNull() ?: return@synchronized null
        queue.removeFirst()
        val live = refsLive(head.callRefs)
        if (live) showing = true
        DrainEntry(head, live)
    }

    /** Shows the next queued card; true when it was dropped and the caller should try the next one. */
    private fun drainNext(): Boolean {
        val pick = pickQueuedForDrain() ?: return false
        val entry = pick.card
        if (!pick.refsLive) {
            dropQueuedEntry(entry)
            return true
        }
        if (!presenterAvailable(entry.presenter)) {
            synchronized(lock) { showing = false }
            Log.w(TAG, "queued card presenter unavailable; dropping ${entry.card.cardId}")
            dropQueuedEntry(entry)
            return true
        }
        val shown = safeShow(entry.presenter, entry.card)
        val outcome = finishQueuedShow(entry, shown)
        if (outcome.hide) hideCardOnPresenter(entry.presenter, entry.card.cardId)
        if (outcome.drop) {
            Log.w(TAG, "queued card could not be shown; dropping ${entry.card.cardId}")
            dropQueuedEntry(entry)
            return true
        }
        if (outcome.releaseQueue) entry.queueToken?.release()
        return false
    }

    private fun finishQueuedShow(entry: QueuedCard, shown: Boolean): QueuedShowOutcome = synchronized(lock) {
        showing = false
        if (isBlockedLocked()) {
            // A higher-priority surface took the foreground during the attempt: keep the
            // queued promise and its lease, and take a card that did attach back off screen.
            queue.addFirst(entry)
            return@synchronized QueuedShowOutcome(hide = shown)
        }
        if (!shown) return@synchronized QueuedShowOutcome(drop = true)
        if (entry.card.actions.isEmpty()) {
            visible = VisibleCard(entry.card, entry.presenter, entry.callRefs, retainedQueueToken = entry.queueToken)
            return@synchronized QueuedShowOutcome()
        }
        visible = VisibleCard(entry.card, entry.presenter, entry.callRefs, retainedQueueToken = null)
        QueuedShowOutcome(releaseQueue = true)
    }

    /** Requeues the visible card in front of the queue, keeping one lease held throughout. */
    private fun requeueVisibleLocked(): VisibleCard? {
        val current = visible ?: return null
        visible = null
        val token = lease.acquire(QUEUE_SURFACE_PREFIX + current.card.cardId)
        queue.addFirst(
            QueuedCard(
                card = current.card,
                presenter = current.presenter,
                callRefs = current.callRefs,
                queueToken = token,
            ),
        )
        // Acquiring the same surface id replaces an informational card's retained token; release
        // the old handle anyway in case a presenter gave the card a different id.
        current.retainedQueueToken?.release()
        return current
    }

    private fun dropQueuedEntry(entry: QueuedCard) {
        entry.queueToken?.release()
        dropDeadRefs(entry.callRefs)
    }

    private fun isBlockedLocked(): Boolean =
        choiceForegroundId != null || ConfirmOverlayManager.hasVisible()

    private fun refsLive(refs: CallRefs): Boolean =
        refs.place.all(placeCalls::isRefLive) && refs.contact.all(contactCalls::isRefLive)

    private fun dropDeadRefs(refs: CallRefs) {
        refs.place.forEach(placeCalls::dropQueuedRef)
        refs.contact.forEach(contactCalls::dropQueuedRef)
    }

    private fun pruneProtectedRefsLocked() {
        protectedPlaceRefs.retainAll(placeCalls::isRefLive)
        protectedContactRefs.retainAll(contactCalls::isRefLive)
    }

    @Suppress("TooGenericExceptionCaught") // presenter availability failures only skip this card
    private fun presenterAvailable(presenter: CardPresenter): Boolean = try {
        presenter.isAvailable()
    } catch (e: Exception) {
        Log.w(TAG, "card availability check failed: ${e.javaClass.simpleName}")
        false
    }

    @Suppress("TooGenericExceptionCaught") // presenter failures must only drop this card
    private fun safeShow(presenter: CardPresenter, card: AssistantCard): Boolean = try {
        presenter.show(card)
    } catch (e: Exception) {
        Log.w(TAG, "card publish failed: ${e.javaClass.simpleName}")
        false
    }

    private fun hideCardOnPresenter(presenter: CardPresenter, cardId: String) {
        runCatching { presenter.hide(cardId) }
            .onFailure { Log.w(TAG, "card hide failed: ${it.javaClass.simpleName}") }
    }

    private fun callRefsOf(card: AssistantCard): CallRefs {
        val place = LinkedHashSet<String>()
        val contact = LinkedHashSet<String>()
        for (action in card.actions) {
            when (action) {
                is CardAction.Call -> place += action.placeRef
                is CardAction.CallContact -> contact += action.contactRef
                else -> Unit
            }
        }
        return CallRefs(place, contact)
    }

    private companion object {
        const val TAG = "CardSurfaceArbiter"
        const val QUEUE_SURFACE_PREFIX = "card-queue:"
    }
}
