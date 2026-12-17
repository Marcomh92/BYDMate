package com.bydmate.app.agent.choice

/**
 * Port the choice session uses to coordinate choice-over-card foreground priority with the card
 * broker without making the session/history layer depend on the cards layer.
 */
interface ChoiceSurfaceArbiter {

    /**
     * Gives a choice presentation priority over any visible card and returns whether the choice
     * overlay may be shown immediately (false when a higher-priority confirmation is visible or
     * when the current turn may not acquire a surface lease, such as an automation origin).
     */
    fun beginChoicePresentation(choiceId: String): Boolean

    /** Ends the choice foreground owned by [choiceId] once that session leaves the screen. */
    fun onChoiceEnded(choiceId: String)
}
