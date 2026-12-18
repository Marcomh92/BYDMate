package com.bydmate.app.agent.choice

import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.place.PlaceCandidateStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the single live "pick one" session.
 *
 * Only one session exists at a time: presenting a second list replaces the first, which keeps the
 * user's next utterance unambiguous. A session dies when it is resolved, cancelled, replaced, or
 * [TTL_MS] after it was presented; after death the same id can never resolve again, so a model that
 * replays an old id gets [ChoiceOutcome.Expired] rather than a stale option.
 *
 * Every state transition runs under one lock because the session is touched from the main looper (a
 * tap, the window's own timer) and from the agent's coroutine (presenting, spoken ordinals). The
 * presenter is always called *outside* the lock: it may wait on the main thread to attach a window,
 * and the main thread itself takes this lock for a tap.
 *
 * A live session awaits the driver's pick — even when the screen is unavailable and the list is
 * spoken-only — so it holds a [SessionSurfaceLease] for its whole life (bounded by [TTL_MS]). The
 * lease is released on resolution, cancellation, replacement and both expiry paths. On resolution
 * the selected pick is handed to [ChoiceSelectionBridge] — acquiring the pick's lease before the
 * choice lease is released — so the follow-up turn stays pinned until the pick is consumed.
 *
 * Choices are foreground priority over cards and are never queued behind them. Presentation asks
 * [ChoiceSurfaceArbiter] to take the foreground first (which requeues a visible card and hides it),
 * then shows the list; ending the session for any reason tells the broker to drain the next
 * queued surface. An automation-origin presentation (`SessionSurfaceLease.allowsAcquire() ==
 * false`) shows/hides no overlay and leaves no foreground lease. Every presented session also
 * arms a [ChoiceExpiryTimer] so a list that was never drawn (missing overlay permission or a
 * confirmation already visible) still expires at [TTL_MS], releases its lease and drains the
 * broker queue.
 */
@Suppress("TooManyFunctions") // session lifecycle, lease hand-off and candidate-store hooks live together
@Singleton
class ChoiceSessionManager @Inject constructor(
    private val presenter: ChoicePresenter,
    private val clock: ChoiceClock,
    private val selections: ChoiceSelectionBridge,
) {
    private var nextId = 1
    private var session: ChoiceSession? = null
    private val choiceEndedListeners = CopyOnWriteArrayList<(String) -> Unit>()

    /**
     * Registers a listener invoked with the choice id when a list ends without a selection:
     * cancellation, either expiry path, or replacement by a new presentation. Resolution does not
     * invoke it, so a caller can carry a choice-bound continuation into the picked turn. The
     * listener runs outside this manager's lock and its failures are contained.
     */
    internal fun addChoiceEndedListener(listener: (String) -> Unit) {
        choiceEndedListeners += listener
    }

    // Method injection keeps manual constructions in unit tests working; when present it clears
    // or selects the matching place candidate snapshot so the follow-up needs no API call.
    private var placeCandidates: PlaceCandidateStore? = null

    /** Called by Hilt after construction; call manually in unit tests that verify snapshot reuse. */
    @Inject
    internal fun injectPlaceCandidates(store: PlaceCandidateStore) {
        placeCandidates = store
    }

    // Method injection again: null until Hilt injects it, where a manual construction keeps the
    // session behavior of tests that do not exercise the pending-surface pin.
    private var leaseSlot: SessionSurfaceLease.Slot? = null
    private var surfaceLease: SessionSurfaceLease? = null
    private var surfaceArbiter: ChoiceSurfaceArbiter? = null
    /** Test seam: injects a deterministic expiry scheduler in manual constructions. */
    internal var expirySchedule: ((String, Long, (String) -> Unit) -> Unit)? = null
    /** Test seam: cancels the deterministic expiry scheduler task. */
    internal var expiryCancel: ((String) -> Unit)? = null

    /** Called by Hilt after construction; call manually in unit tests of the pending-surface pin. */
    @Inject
    internal fun injectSurfaceLease(lease: SessionSurfaceLease) {
        leaseSlot = lease.slot()
        surfaceLease = lease
    }

    /** Called by Hilt after construction; coordinates choice priority with the card broker. */
    @Inject
    internal fun injectSurfaceArbiter(arbiter: ChoiceSurfaceArbiter) {
        surfaceArbiter = arbiter
    }

    /** Called by Hilt after construction; makes the TTL expire even when no overlay attached. */
    @Inject
    internal fun injectChoiceExpiryTimer(timer: ChoiceExpiryTimer) {
        expirySchedule = timer::schedule
        expiryCancel = timer::cancel
    }

    /**
     * Creates and shows a new session.
     *
     * @param kind domain tag handed back in [ChoiceSelection.kind] so the caller can tell an
     *   option from a phone-contact list from one from a destination list.
     * @param onSessionCreated invoked after the session is live and before the overlay is shown,
     *   so callers can install payload keyed by [ChoiceSession.id] without racing the first tap.
     * @throws IllegalArgumentException when [options] is empty — a list with nothing to pick is a
     *   caller bug, not a user-visible state.
     */
    fun present(
        kind: String,
        title: String?,
        options: List<ChoiceOption>,
        onSessionCreated: ((ChoiceSession) -> Unit)? = null,
    ): PresentedChoice {
        require(options.isNotEmpty()) { "a choice session needs at least one option" }
        val created: ChoiceSession
        val previous: String?
        synchronized(this) {
            created = ChoiceSession(
                id = "c" + nextId++,
                kind = kind,
                title = title,
                options = options,
                createdAtMs = clock.nowMs(),
            )
            previous = session?.id
            session = created
            leaseSlot?.acquire(CHOICE_SURFACE_PREFIX + created.id, TTL_MS)
        }
        previous?.let { expiryCancel?.invoke(it) }
        expirySchedule?.invoke(created.id, TTL_MS) { id -> onExpired(id) }
        val automation = surfaceLease?.allowsAcquire() == false
        val canShow = if (automation) {
            previous?.let { surfaceArbiter?.onChoiceEnded(it) }
            false
        } else {
            surfaceArbiter?.beginChoicePresentation(created.id) ?: true
        }
        // A pick from the list being replaced must not land in a turn about the new one.
        selections.clear()
        placeCandidates?.onChoicePresented(kind)
        previous?.let(::notifyChoiceEnded)
        onSessionCreated?.invoke(created)
        if (!automation) previous?.let(presenter::hide)
        return PresentedChoice(created, !automation && canShow && presenter.show(created))
    }

    /** The live session, or null when there is none or it has timed out. */
    fun current(): ChoiceSession? {
        var expired: String? = null
        val live = synchronized(this) {
            val candidate = session ?: return@synchronized null
            if (clock.nowMs() - candidate.createdAtMs < TTL_MS) return@synchronized candidate
            session = null
            leaseSlot?.release()
            expired = candidate.id
            null
        }
        expired?.let {
            expiryCancel?.invoke(it)
            placeCandidates?.onChoiceClosed(it)
            notifyChoiceEnded(it)
            presenter.hide(it)
            surfaceArbiter?.onChoiceEnded(it)
        }
        return live
    }

    /** Resolves a 1-based ordinal as announced to the user. */
    fun resolveIndex(index: Int): ChoiceOutcome {
        var hide: String? = null
        var expired: String? = null
        val outcome = synchronized(this) {
            val live = session ?: return@synchronized ChoiceOutcome.Expired
            if (clock.nowMs() - live.createdAtMs >= TTL_MS) {
                session = null
                leaseSlot?.release()
                hide = live.id
                expired = live.id
                return@synchronized ChoiceOutcome.Expired
            }
            if (index < 1 || index > live.options.size) {
                return@synchronized ChoiceOutcome.Unknown("no option $index")
            }
            session = null
            hide = live.id
            selected(live, live.options[index - 1], index).also { outcome ->
                selections.put(outcome.selection)
                leaseSlot?.release()
            }
        }
        expired?.let { id ->
            placeCandidates?.onChoiceClosed(id)
            notifyChoiceEnded(id)
        }
        hide?.let(presenter::hide)
        notifiedSelection(outcome)
        val endedId = if (outcome is ChoiceOutcome.Selected) hide else expired
        endedId?.let {
            expiryCancel?.invoke(it)
            surfaceArbiter?.onChoiceEnded(it)
        }
        return outcome
    }

    /** Resolves an option id, used by an overlay tap. Ids are validated against the live session. */
    fun resolveOptionId(optionId: String): ChoiceOutcome {
        var hide: String? = null
        var expired: String? = null
        val outcome = synchronized(this) {
            val live = session ?: return@synchronized ChoiceOutcome.Expired
            if (clock.nowMs() - live.createdAtMs >= TTL_MS) {
                session = null
                leaseSlot?.release()
                hide = live.id
                expired = live.id
                return@synchronized ChoiceOutcome.Expired
            }
            val index = live.options.indexOfFirst { it.id == optionId }
            if (index < 0) return@synchronized ChoiceOutcome.Unknown("unknown option")
            session = null
            hide = live.id
            selected(live, live.options[index], index + 1).also { outcome ->
                selections.put(outcome.selection)
                leaseSlot?.release()
            }
        }
        expired?.let { id ->
            placeCandidates?.onChoiceClosed(id)
            notifyChoiceEnded(id)
        }
        hide?.let(presenter::hide)
        notifiedSelection(outcome)
        val endedId = if (outcome is ChoiceOutcome.Selected) hide else expired
        endedId?.let {
            expiryCancel?.invoke(it)
            surfaceArbiter?.onChoiceEnded(it)
        }
        return outcome
    }

    /** Drops the live session without a selection. Returns true when one was actually live. */
    fun cancel(): Boolean {
        val live = synchronized(this) {
            val current = session ?: return@synchronized null
            session = null
            leaseSlot?.release()
            current
        } ?: return false
        expiryCancel?.invoke(live.id)
        placeCandidates?.onChoiceClosed(live.id)
        notifyChoiceEnded(live.id)
        presenter.hide(live.id)
        surfaceArbiter?.onChoiceEnded(live.id)
        return true
    }

    /** Called by the overlay's own auto-hide timer so a stale window and the session die together. */
    fun onExpired(choiceId: String) {
        val matched = synchronized(this) {
            if (session?.id != choiceId) return@synchronized false
            session = null
            leaseSlot?.release()
            true
        }
        if (matched) {
            expiryCancel?.invoke(choiceId)
            placeCandidates?.onChoiceClosed(choiceId)
            notifyChoiceEnded(choiceId)
            presenter.hide(choiceId)
            surfaceArbiter?.onChoiceEnded(choiceId)
        }
    }

    private fun notifyChoiceEnded(choiceId: String) {
        choiceEndedListeners.forEach { listener -> runCatching { listener(choiceId) } }
    }

    private fun notifiedSelection(outcome: ChoiceOutcome) {
        val selection = (outcome as? ChoiceOutcome.Selected)?.selection ?: return
        placeCandidates?.onSelection(selection)
    }

    private fun selected(live: ChoiceSession, option: ChoiceOption, index: Int): ChoiceOutcome.Selected =
        ChoiceOutcome.Selected(
            ChoiceSelection(
                choiceId = live.id,
                index = index,
                optionId = option.id,
                label = option.label,
                kind = live.kind,
            ),
        )

    companion object {
        /** Mirrors `AgentOrchestrator.FOLLOW_UP_WINDOW_MS` (60 s, private there): the list must not
         *  outlive the mic turn that would let the user answer it. Keep the two in sync. */
        const val TTL_MS = 60_000L
        private const val CHOICE_SURFACE_PREFIX = "choice:"
    }
}
