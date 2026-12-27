package com.bydmate.app.assistant.ports

import java.util.Locale

/**
 * A name the driver uses that speech recognition tends to get wrong: [name] is the right spelling
 * (as in the contacts), [heard] are examples of what recognition wrote instead, oldest first.
 */
data class NameHint(
    /** Stable `n<n>` id, accepted by `forget`. */
    val id: String,
    val name: String,
    val heard: List<String> = emptyList(),
)

/** Read access to the driver's saved names, for lookups that matched nothing. */
fun interface NameHintsPort {
    /** Every saved name, oldest first. */
    fun names(): List<NameHint>

    companion object {
        /** Source without names. */
        val None: NameHintsPort = NameHintsPort { emptyList() }
    }
}

private val NOT_WORD = Regex("[^\\p{L}\\p{M}\\p{N}]+")

/** Comparison form of a spoken name: lowercase words without punctuation, so "Wie hem?" equals "wie hem". */
internal fun spokenKey(text: String): String =
    text.lowercase(Locale.ROOT).replace(NOT_WORD, " ").trim()

/** The saved names that recognition wrote as [asked] before; several names can share one misheard form. */
internal fun NameHintsPort.namesHeardAs(asked: String): List<String> {
    val key = spokenKey(asked)
    if (key.isEmpty()) return emptyList()
    return names().filter { hint -> hint.heard.any { spokenKey(it) == key } }.map { it.name }
}

/**
 * Model-facing hint for a person lookup of [asked] that matched nothing. It never picks a name: it
 * names the saved candidates, or reminds the model of the NAMES block, and leaves the choice to it.
 * [askHint] is the tool's own instruction for when no saved name fits.
 */
internal fun NameHintsPort.notFoundHint(asked: String, askHint: String): String {
    val candidates = namesHeardAs(asked)
    return when {
        candidates.isNotEmpty() ->
            "Speech recognition wrote these saved names as those words before: " +
                "${candidates.joinToString(", ")}. If one fits what the driver wants, try again with " +
                "that name now, without asking; if more than one could be meant, ask which. " +
                "Otherwise: $askHint"
        names().isNotEmpty() ->
            "The words may be a misheard name: if one in NAMES sounds alike, try again with it now. " +
                "Otherwise: $askHint $LEARN_NAME_HINT"
        else -> "$askHint $LEARN_NAME_HINT"
    }
}

/**
 * Extra hint for a place found or missed after no contact matched the same words, so the model does
 * not take a business for a person whose name was misheard.
 */
internal fun NameHintsPort.contactMissHint(): String {
    val retry = if (names().isEmpty()) "ask who" else "try again with the one in NAMES that sounds alike, else ask who"
    return "No contact matched these words. If a person was meant, $retry. $LEARN_NAME_HINT"
}

private const val LEARN_NAME_HINT =
    "It may be a misheard name; the driver can also spell it. Once it is clear who was meant, include " +
        "in your next question whether to remember that these words mean that name; after a yes, in " +
        "one response call remember (text = the name, heard = the misheard words) first and then call or " +
        "confirm, with no spoken sentence. If remember fails, still do the action."
