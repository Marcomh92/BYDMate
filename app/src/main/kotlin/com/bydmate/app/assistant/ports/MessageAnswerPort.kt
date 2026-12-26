package com.bydmate.app.assistant.ports

/**
 * Takes the driver's spoken answer to a question the message queue asked ("Shall I read it?",
 * "Shall I continue?"). Implemented by the messages capability, consulted by the voice bridge.
 */
interface MessageAnswerPort {
    /**
     * Offers one final utterance. [isYes] is true or false for a word of the closed yes/no
     * vocabulary and null for anything else.
     *
     * Returns the action that applies the answer when the utterance answers an open question:
     * the caller then stops the question and starts no turn. Returns null when the utterance is
     * a normal turn.
     */
    fun claimAnswer(isYes: Boolean?): (() -> Unit)?

    /**
     * Runs [interrupt], which stops the assistant's speech because the driver started to talk.
     * An open question stays answerable: what the driver says may be its answer.
     */
    fun duringBargeIn(interrupt: () -> Unit)

    /** [isHeld] is true on a thread that holds the voice bridge's turn lock. */
    fun attachBridgeLock(isHeld: () -> Boolean) {}

    /**
     * Gives access to the voice session. [captureSession] remembers the session open now and
     * returns what closes exactly that one, unless the driver used it since; null when none is
     * open. The closer returns false while a turn still runs in the session, to be tried again.
     * The end of a session stops what is being spoken, so nothing may start right behind it.
     */
    fun attachSession(captureSession: () -> (() -> Boolean)?) {}
}
