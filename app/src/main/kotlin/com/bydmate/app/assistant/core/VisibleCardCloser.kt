package com.bydmate.app.assistant.core

/**
 * Lets a running tool take the card off the screen at once, before what follows it happens. The
 * Stage implements it; tools reach it through their turn's capability scope. Both removals are
 * harness-owned card removals (AV-02) and both leave a confirmation card to its own confirm,
 * cancel and expiry flow.
 */
interface VisibleCardCloser {
    /**
     * `close_card`: closes the card on screen now. Returns false when nothing was closed because
     * the close must still be applied at the turn's reply: a confirmation card (closing it early
     * would cancel a proposal the same turn may still confirm), or no screen is connected.
     */
    fun closeForRequest(): Boolean

    /**
     * Closes the card on screen because a tool is about to start a route or has claimed a call, and
     * queues the matching event for the next turn. A confirmation card stays.
     */
    fun closeForAction()

    /** No screen connected: detached automation turns, card taps (already closed) and tests. */
    object None : VisibleCardCloser {
        override fun closeForRequest(): Boolean = false

        override fun closeForAction() = Unit
    }
}
