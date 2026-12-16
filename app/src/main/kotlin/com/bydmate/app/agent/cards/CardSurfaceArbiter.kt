package com.bydmate.app.agent.cards

import com.bydmate.app.agent.choice.ChoiceSessionManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps an information card and a live choice list from competing on screen.
 *
 * The choice overlay is the interactive chooser the driver answers by voice or tap; an info card
 * emitted in the same moment would duplicate that surface. Cards are suppressed while a choice
 * session is live; a presented choice is never displaced by a card.
 */
@Singleton
class CardSurfaceArbiter @Inject constructor(
    private val choices: ChoiceSessionManager,
) {
    /** True when no live choice session is waiting for the driver's answer. */
    fun canShow(): Boolean = choices.current() == null
}
