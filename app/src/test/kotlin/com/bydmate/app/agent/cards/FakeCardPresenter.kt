package com.bydmate.app.agent.cards

/**
 * Test double for [CardPresenter]: records every emission attempt so gate and
 * tool tests can assert what reached the screen without touching the overlay.
 */
class FakeCardPresenter : CardPresenter {
    /** Cards passed to [show], in order. */
    val shown = mutableListOf<AssistantCard>()

    /** Ids passed to [hide], in order. */
    val hidden = mutableListOf<String>()

    var isAvailableCalls = 0
        private set
    var showCalls = 0
        private set

    /** Reported by [isAvailable]; flip to simulate a missing overlay permission. */
    var available = true

    /** Returned by [show] when it does not throw; flip to simulate a refused card. */
    var showResult = true

    /** When non-null, [show] throws this instead of recording. */
    var showThrows: Throwable? = null

    /** When non-null, [isAvailable] throws this instead of returning [available]. */
    var availableThrows: Throwable? = null

    override fun isAvailable(): Boolean {
        isAvailableCalls++
        availableThrows?.let { throw it }
        return available
    }

    override fun show(card: AssistantCard): Boolean {
        showCalls++
        showThrows?.let { throw it }
        shown += card
        return showResult
    }

    override fun hide(cardId: String) {
        hidden += cardId
    }

    fun reset() {
        shown.clear()
        hidden.clear()
        isAvailableCalls = 0
        showCalls = 0
        available = true
        showResult = true
        showThrows = null
        availableThrows = null
    }
}
