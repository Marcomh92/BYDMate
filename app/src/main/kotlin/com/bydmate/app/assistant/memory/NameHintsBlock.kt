package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.ports.NameHint

/**
 * Renders the System[1] NAMES block: the driver's saved names with what speech recognition made of
 * them, and the rule for reading them. The model decides whether a name is meant; no app code ever
 * replaces words. The block has its own budget ([MAX_BLOCK_BYTES]) so names never crowd out facts.
 */
internal object NameHintsBlock {

    /** Maximum size of the rendered block in UTF-8 bytes; the write path refuses a name over it. */
    const val MAX_BLOCK_BYTES = 2 * 1024

    private const val HEADER =
        "NAMES (names the driver uses that speech recognition gets wrong; ids are for forget)\n" +
            "The driver's words come from speech recognition, which may write such a name as ordinary " +
            "words that sound alike. The heard forms are examples; similar-sounding variants count too. " +
            "If the words make no sense as written but do with a name below, read them as that name and " +
            "use it exactly as spelled here, also where a rule says to use a name as said. If the words " +
            "make sense as written, keep them. If both fit, ask."

    /** The block for [names], or a blank string when there are none. */
    fun render(names: List<NameHint>): String {
        if (names.isEmpty()) return ""
        return names.joinToString(separator = "\n", prefix = "$HEADER\n") { hint ->
            val heard = hint.heard.joinToString(", ") { "\"$it\"" }
            if (heard.isEmpty()) "- [${hint.id}] ${hint.name}" else "- [${hint.id}] ${hint.name}; heard as $heard"
        }
    }

    fun fits(names: List<NameHint>): Boolean =
        render(names).toByteArray(Charsets.UTF_8).size <= MAX_BLOCK_BYTES
}
