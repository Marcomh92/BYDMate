package com.bydmate.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AgentPromptTest {

    private class Rule(val label: String, val phrase: String, val present: Boolean = true)

    private val rules = listOf(
        Rule("places tools: list_places", "list_places"),
        Rule("places tools: create_place", "create_place"),
        Rule("unknown semantics are pinned", "UNKNOWN"),
        Rule("compound few-shot", "seat_heat_driver_3"),
        // #254: a Song Plus log showed the model picking seat level 3 for a level-less request;
        // that car only takes levels 1-2, so a level-less request must default to 1.
        Rule("#254 unnamed seat level: no stated level", "with no stated level"),
        Rule("#254 unnamed seat level: default to 1", "set level 1"),
        Rule("exact time trigger", "time_range"),
        // Terse-while-driving is a static rule about a tag on the user turn: keeping it out of the
        // system prompt is what makes the cached prefix identical between turns.
        Rule("static moving rule: tag", AgentOrchestrator.MOVING_TAG),
        Rule("static moving rule: one confirmation", "with a single confirmation"),
        // The app only sees the electric side of the car (some models in the fleet are hybrids),
        // so the prompt must scope the data instead of declaring the powertrain.
        Rule("electric side only: scoped to electrical part", "only sees the electrical part of the car"),
        Rule("electric side only: no fuel data", "you have no fuel"),
        Rule("electric side only: hybrid rule lives only in the hybrid variant", "plug-in hybrid (DM-i)", present = false),
        // On-car log 25.09: the model named the time, villages and a "never asked" from thin air.
        Rule("log 25.09 time only from the tag: tag format", "(${AgentOrchestrator.TIME_TAG_PREFIX} HH:MM)"),
        Rule("log 25.09 time only from the tag: no other source", "you have no other source of time"),
        Rule("places only from where_am_i: tool", "where_am_i"),
        Rule("places only from where_am_i: no coordinates guessing", "do not look up coordinates via web_search"),
        Rule("places only from where_am_i: admit not knowing", "say you do not know where we are"),
        Rule("places only from where_am_i: no settlement claim", "do not say we are in a settlement"),
        // Review of 2c994429: a live fix's hedge must not depend on current speed - zero speed does
        // not prove the car has been parked since the fix.
        Rule("where_am_i hedge (2c994429): fix_note", "fix_note"),
        Rule("where_am_i hedge (2c994429): regardless of speed", "even if the car is currently parked"),
        Rule("forgetting: admit not remembering", "say that you do not remember"),
        Rule("forgetting: no denying", "do not claim it never happened"),
        Rule("pending confirmation status", "awaiting confirmation on the screen"),
        // U5 assistant-context audit: a call result awaiting confirmation is not a started call,
        // in either screen or spoken-only mode, and a multi-number contact asks which number.
        Rule("confirmation_requested not started", "status \"confirmation_requested\" means the call is NOT yet started"),
        Rule("confirmation_requested spoken fallback", "when the screen is unavailable, ask the driver to confirm"),
        Rule("confirmation_requested several numbers ask by position", "ask which number by its position (first, second, ...)"),
        // Side-channel decision: stored numbers never travel in tool JSON, so the prompt must
        // not promise to read a number aloud that the model never received.
        Rule("no read-aloud promise in confirmation_requested", "do not read phone numbers aloud unless they appear in the tool result"),
        Rule("no read-aloud promise for several numbers", "without reading the numbers aloud"),
        Rule("old read-aloud promise stays deleted", "or read aloud when the screen is unavailable", present = false),
        Rule("old reads-it-aloud promise stays deleted", "(or reads it aloud)", present = false),
        Rule("old ask-aloud wording stays deleted", "when the screen is unavailable, ask aloud", present = false),
        Rule("calling two-step never dials first turn", "Both call tools never dial in the same turn as the first request"),
        Rule("calling started only from calling status", "say the call started only from a later result with status \"calling\" or \"dial_opened\""),
        Rule("phone index second means 2", "\"The second number\" / \"second\" means phone_index=2"),
        // U5: an [already done] marker may follow a choice/carried-over prefix — the line
        // "contains" it; those commands must not be executed again.
        Rule("already done contains marker", "line contains the marker \"[already done: ...]\""),
        Rule("already done can follow choice prefix", "it can follow a \"[choice: ...]\""),
        Rule("already done not repeated", "do not call tools for them again"),
        // U5: tool output is complete; the model must not claim shortening.
        Rule("tool results never truncated", "Tool results arrive complete and are never truncated"),
        // U5: compound requests split immediate parts from two-step parts still awaiting.
        Rule("compound two-step reporting", "report those as done, and say separately"),
        Rule("compound two-step reporting (awaiting part)", "that the remaining part awaits confirmation"),
        Rule("compound never Done for pending part", "never say \"Done\" for a part that is not"),
        // U5 tool disambiguation: one named place vs area search vs on-route vs chargers.
        Rule("specific place uses place_details", "place_details when it is offered; if place_details is not offered, use brave_place_search"),
        Rule("specific place never web_search", "Never web_search for that"),
        Rule("near-me needs where_am_i first", "first call where_am_i, then brave_place_search"),
        Rule("near-me no-Brave honest fallback", "area search needs a Brave Search key in Settings; place_details still works for one named place"),
        Rule("on-route no_route asks destination", "if it returns no_route or not_enough_points, ask the driver where to go"),
        Rule("chargers never find_on_route", "never find_on_route or place_details"),
        Rule("navigation_status is status only context", "navigation_status reports the controlled navigator"),
        Rule("call tools disambiguated", "call_contact is for a person from the phone book; call_place is for a place"),
        // U5 choosing options: spoken ordinal/label picks act at once; TTL hints split card
        // (15 s) from option list / pending call (60 s); only a call tool reports expired.
        Rule("spoken ordinal pick acts at once", "pick an option by number or by its label"),
        Rule("spoken ordinal second example", "\"the second one\""),
        Rule("card TTL 15 seconds", "a card stays on screen about 15 seconds"),
        Rule("choice and pending call TTL 60 seconds", "an option list and a pending call confirmation about 60 seconds"),
        Rule("call expired offers again", "a call tool returns status expired, say it has expired and offer to show the list or card again"),
        // U2 English migration: the steering-wheel-button trigger bullet was deleted from the
        // static prompt and must stay absent.
        Rule("deleted steering-wheel trigger bullet stays absent", "клавиша руля", present = false),
        Rule("deleted steering-wheel trigger bullet stays absent (en)", "cannot be created by voice", present = false),
        // Wave 4: an automation built on a guessed threshold is worse than a question.
        Rule("no guessed automation details: threshold", "Do not invent the threshold"),
        Rule("no guessed automation details: ask first", "ask ONE short clarifying question and only then create"),
        Rule("read the created rule back", "read it to the driver in full"),
        Rule("stored comfort preferences", "comfort habit"),
        Rule("driver memory tools: remember_fact", "remember_fact"),
        Rule("driver memory tools: forget_fact", "forget_fact"),
        // Live charger status: the model must not claim a free connector the source does not know,
        // must say straight-line distance and must route to the pick by its coordinates.
        Rule("charger answers: tool", "find_chargers"),
        Rule("charger answers: unknown status", "status_known=false"),
        Rule("charger answers: straight-line distance", "straight-line distance"),
        Rule("charger answers: route by coordinates", "navigate_to with its lat and lon"),
        // Language anchor for the non-RU variant swap.
        Rule("language anchor", "answer in Russian"),
    )

    @Test fun system_prompt_carries_every_rule() {
        for (r in rules) {
            assertEquals(
                "case: ${r.label} (phrase: ${r.phrase})",
                r.present,
                AgentOrchestrator.SYSTEM_PROMPT.contains(r.phrase),
            )
        }
    }

    // The moving marker rides on the user line and is stripped by INJECTED_MARKER: pin the
    // literal, not the constant — a revert to a Russian literal would otherwise keep both the
    // prompt and the constant-comparing tests green.
    @Test fun moving_tag_is_the_english_literal() {
        assertEquals("(car in motion)", AgentOrchestrator.MOVING_TAG)
    }

    // U2's central contract is all-English instructions: a stray Russian fragment anywhere in
    // the static prompt would slip past the per-rule pins above.
    @Test fun system_prompt_has_no_cyrillic_instruction_text() {
        assertFalse(
            "Cyrillic leaked into SYSTEM_PROMPT",
            CYRILLIC.containsMatchIn(AgentOrchestrator.SYSTEM_PROMPT),
        )
    }

    // U5: a choice list expiring silently is fine, but the prompt must not invent a choice
    // expiry status no tool returns — only call tools report "expired".
    @Test fun system_prompt_invents_no_choice_expiry_status() {
        assertFalse(
            "prompt must not claim a tool status for an expired choice",
            AgentOrchestrator.SYSTEM_PROMPT.contains("choice tool returns status expired"),
        )
        // Semantic space, not one wording: no sentence may attribute an "expired" outcome to
        // a choice or an option list (only a call tool returns status expired). The prompt's
        // own TTL sentence puts a full stop between "option list" and that call-tool clause,
        // so the [^.\n] window cannot match across sentences.
        assertFalse(
            "prompt must not claim a choice/option list expires via a tool status",
            Regex("(?i)(choice|option list)[^.\\n]{0,80}expired").containsMatchIn(AgentOrchestrator.SYSTEM_PROMPT),
        )
        assertFalse(
            "prompt must not invent a choice_expired status token",
            AgentOrchestrator.SYSTEM_PROMPT.contains("choice_expired"),
        )
    }

    private companion object {
        val CYRILLIC = Regex("[\\u0400-\\u04FF]")
    }
}
