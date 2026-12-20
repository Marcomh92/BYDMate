package com.bydmate.app.voice

/**
 * Normalizes a spoken phrase for collision detection and matching.
 * Lowercase, the Russian yo letter folded to its ye counterpart, strip non-letter/digit, split,
 * drop filler words, join with a single space.
 * No stemming: "open the window" and "open the windows" are different phrases, for matching and for
 * collisions alike. Pure and deterministic.
 */
object VoicePhrase {
    // Politeness and address words that never change what the driver asked for.
    internal val FILLERS = setOf("пожалуйста", "можешь", "мне", "слушай", "эй")

    /** The key two phrases collide on: equal exactly when [isExact] holds between them. */
    fun normalize(phrase: String): String = words(phrase).joinToString(" ")

    /** The words of [phrase] as spoken, without stemming: script-safe folding, no punctuation, no
     *  fillers. Matching and collisions are judged on these, so "open the windows" is not "open the window". */
    fun words(phrase: String): List<String> =
        VoiceText.fold(phrase)
            .split(' ')
            .filter { it.isNotEmpty() && it !in FILLERS }

    /** [phrase] is the whole of [heard], word for word after normalization. */
    fun isExact(heard: String, phrase: String): Boolean {
        val words = words(phrase)
        return words.isNotEmpty() && words == words(heard)
    }
}
