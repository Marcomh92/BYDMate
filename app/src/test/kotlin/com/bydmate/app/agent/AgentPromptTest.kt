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

    private companion object {
        val CYRILLIC = Regex("[\\u0400-\\u04FF]")
    }
}
