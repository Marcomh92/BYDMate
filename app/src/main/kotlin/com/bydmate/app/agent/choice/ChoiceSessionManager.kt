package com.bydmate.app.agent.choice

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
 */
@Singleton
class ChoiceSessionManager @Inject constructor(
    private val presenter: ChoicePresenter,
    private val clock: ChoiceClock,
    private val selections: ChoiceSelectionBridge,
) {
    private var nextId = 1
    private var session: ChoiceSession? = null

    /**
     * Creates and shows a new session.
     *
     * @param kind domain tag handed back in [ChoiceSelection.kind] so the caller can tell an
     *   option from a phone-contact list from one from a destination list.
     * @throws IllegalArgumentException when [options] is empty — a list with nothing to pick is a
     *   caller bug, not a user-visible state.
     */
    fun present(kind: String, title: String?, options: List<ChoiceOption>): PresentedChoice {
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
        }
        // A pick from the list being replaced must not land in a turn about the new one.
        selections.clear()
        previous?.let(presenter::hide)
        return PresentedChoice(created, presenter.show(created))
    }

    /** The live session, or null when there is none or it has timed out. */
    fun current(): ChoiceSession? {
        var expired: String? = null
        val live = synchronized(this) {
            val candidate = session ?: return@synchronized null
            if (clock.nowMs() - candidate.createdAtMs < TTL_MS) return@synchronized candidate
            session = null
            expired = candidate.id
            null
        }
        expired?.let(presenter::hide)
        return live
    }

    /** Resolves a 1-based ordinal as announced to the user. */
    fun resolveIndex(index: Int): ChoiceOutcome {
        var hide: String? = null
        val outcome = synchronized(this) {
            val live = session ?: return@synchronized ChoiceOutcome.Expired
            if (clock.nowMs() - live.createdAtMs >= TTL_MS) {
                session = null
                hide = live.id
                return@synchronized ChoiceOutcome.Expired
            }
            if (index < 1 || index > live.options.size) {
                return@synchronized ChoiceOutcome.Unknown("нет варианта $index")
            }
            session = null
            hide = live.id
            selected(live, live.options[index - 1], index)
        }
        hide?.let(presenter::hide)
        return outcome
    }

    /** Resolves an option id, used by an overlay tap. Ids are validated against the live session. */
    fun resolveOptionId(optionId: String): ChoiceOutcome {
        var hide: String? = null
        val outcome = synchronized(this) {
            val live = session ?: return@synchronized ChoiceOutcome.Expired
            if (clock.nowMs() - live.createdAtMs >= TTL_MS) {
                session = null
                hide = live.id
                return@synchronized ChoiceOutcome.Expired
            }
            val index = live.options.indexOfFirst { it.id == optionId }
            if (index < 0) return@synchronized ChoiceOutcome.Unknown("неизвестный вариант")
            session = null
            hide = live.id
            selected(live, live.options[index], index + 1)
        }
        hide?.let(presenter::hide)
        return outcome
    }

    /** Drops the live session without a selection. Returns true when one was actually live. */
    fun cancel(): Boolean {
        val live = synchronized(this) {
            val current = session ?: return@synchronized null
            session = null
            current
        } ?: return false
        presenter.hide(live.id)
        return true
    }

    /** Called by the overlay's own auto-hide timer so a stale window and the session die together. */
    fun onExpired(choiceId: String) {
        val matched = synchronized(this) {
            if (session?.id != choiceId) return@synchronized false
            session = null
            true
        }
        if (matched) presenter.hide(choiceId)
    }

    private fun selected(live: ChoiceSession, option: ChoiceOption, index: Int): ChoiceOutcome =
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
    }
}
