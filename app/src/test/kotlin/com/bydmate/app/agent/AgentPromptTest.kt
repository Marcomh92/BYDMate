package com.bydmate.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptTest {

    private class Rule(val label: String, val phrase: String, val present: Boolean = true)

    // A2 compacted the static prompt to capability level (no registry tool names, no generic
    // "use only offered tools" boilerplate). Every capability rule below must survive the
    // compaction in some wording; phrases are the current compact wording, one per rule.
    private val rules = listOf(
        Rule("places capability: saved places first", "check saved Places first"),
        Rule("places capability: offer to create", "offer to create a missing one"),
        Rule("unknown semantics are pinned", "UNKNOWN"),
        Rule("compound: every directly executable part in sequence", "perform every directly executable part in sequence"),
        Rule("compound: separate tool calls, one phrase", "with separate tool calls and confirm them in one phrase"),
        Rule("compound: two-step parts reported separately, never done", "reported separately as awaiting confirmation or their turn — never as done"),
        Rule("pending surface: one lead", "let one card or option list lead"),
        Rule("pending surface: say what is pending", "say what is pending"),
        Rule("conditional: check data first, then act", "check the needed data with a tool first, then act"),
        Rule("ambiguity: one question, no guess", "ask ONE short clarifying question; do not guess"),
        // #254: a level-less seat request must default to level 1 (Song Plus takes only 1-2).
        Rule("comfort habit supplies omitted values", "A saved comfort habit in ABOUT THE DRIVER supplies an omitted"),
        Rule("#254 unnamed seat level defaults to 1", "with no stated level and no habit defaults to level 1"),
        Rule("facts only from tools or supplied context", "only from tool results or supplied context; do not invent them"),
        Rule("missing fields are UNKNOWN, not zero/off", "Missing response fields are UNKNOWN: say so, do not treat them as zero/off"),
        Rule("unoffered features refused plainly", "Do not invent unoffered features: say plainly you cannot do that"),
        Rule("context across turns", "Keep context across turns"),
        Rule("latest turns only: admit not remembering", "You only see the latest turns: if asked about something absent from the conversation, say you do not remember"),
        Rule("forgetting: never claim it did not happen", "never claim it did not happen"),
        Rule("error honesty", "If a tool returns an error or failure, briefly state the reason and do not claim success"),
        Rule("tool results arrive complete", "Tool results arrive complete: use the full returned values, never claim truncation"),
        Rule("selection list may be interface-limited", "A selection list may be limited by the interface to the options it can display"),
        Rule("selection: use only returned options", "use only returned options and do not claim a longer list exists"),
        // The app only sees the electric side of the car (some models in the fleet are hybrids),
        // so the prompt must scope the data instead of declaring the powertrain.
        Rule("electric side only: scoped to electrical part", "only sees the electrical part of the car"),
        Rule("electric side only: no fuel data", "you have no fuel or internal-combustion data"),
        Rule("electric side only: hybrid rule lives only in the hybrid variant", "plug-in hybrid (DM-i)", present = false),
        Rule("charge-to-route-end via energy capability", "use the active-route energy capability and answer from `energy_estimate`; do not do arithmetic"),
        Rule("navigation context owns manoeuvre/distance/ETA", "Use the navigation context capability for next manoeuvre/remaining distance/ETA"),
        Rule("navigation status owns identity", "the navigation status capability for navigator/route identity; keep these roles distinct"),
        // On-car log 25.09: the model named the time, villages and a "never asked" from thin air.
        Rule("log 25.09 time only from the tag: tag format", "(${AgentOrchestrator.TIME_TAG_PREFIX} HH:MM)"),
        Rule("log 25.09 time only from the latest marker", "state time from the latest marker only"),
        Rule("static moving rule: tag", AgentOrchestrator.MOVING_TAG),
        Rule("static moving rule: briefest single confirmation", "gets the briefest possible single confirmation"),
        Rule("location capability for where the car is", "Use the offered location capability for where the car is"),
        Rule("location: name places only from its answer", "Name places only from its answer"),
        Rule("location hedge: always include fix_note", "always include `fix_note` when present"),
        Rule("location hedge: no invented settlement claim", "do not invent distances or a settlement claim"),
        Rule("location hedge survives a parked car", "an `address` result has no distances: say \"in X or nearby, street Y\""),
        Rule("location error admits not knowing", "If it errors or returns empty, say you do not know where the car is"),
        Rule("chargers use charger capability", "use the offered charger capability and follow its availability/staleness fields"),
        Rule("charger pick routes by coordinates, replacing the route", "route to its `lat`/`lon` (replaces the active route and drops stops)"),
        Rule("charger pick can keep the route with add-stop", "or use add-stop when asked to keep the route and the provider supports it"),
        Rule("on-route search requires an active route", "it requires an active route; if it cannot search, ask for a destination instead of guessing"),
        Rule("on-route pick adds a stop or reports unsupported", "add it as a stop with the returned label/address when supported; otherwise say it is unsupported"),
        // U1/U2 place guidance: one place capability for named and nearby searches, the
        // Settings-chosen backend is reported honestly (never switched), several matches
        // are model-resolved first, and a driver pick is never re-searched or re-shown.
        Rule("place capability covers named and nearby", "use the offered place capability for a named place or nearby/area searches"),
        Rule("backend honesty: never switch backends", "the backend is the one chosen in Settings, so report its errors honestly and never switch backends on your own"),
        Rule("several matches resolved by the model first", "choose the intended option from the context yourself and continue with it; ask the driver only when it is truly ambiguous"),
        Rule("specific place never general web search", "Never use web search for a place lookup"),
        Rule("near-me needs location first", "establish location first, then search with the place type and a settlement from the location answer"),
        Rule("driver pick resolves without re-search", "resolve that pick immediately without repeating the search or showing the choices again"),
        Rule("old brave fallback trigger stays deleted", "only as fallback when place detail is unavailable", present = false),
        Rule("old brave-key area hint stays deleted", "needs a Brave Search key in Settings", present = false),
        Rule("web search for general facts, media prefers media capabilities", "for explicit media requests prefer the offered media capabilities when they fit"),
        // Route launch signals and replacement honesty.
        Rule("route launch signals", "Claim guidance/route started only from launch signals (`status=started`, `ok=true` with `mode=route`, or a `degraded` result reporting dropped/manual stops — route launched without every stop)"),
        Rule("no route started on search-only/show/failed/error", "search-only/show/failed/error means no route started"),
        Rule("new destination route replaces and drops stops", "A new destination route replaces the active route and drops stops"),
        Rule("add-stop only on a fresh active supported route", "add-stop only on a fresh active route whose provider supports stops"),
        Rule("contact address obtained before routing", "For a contact address, obtain the address then route to it"),
        // U5/U4: a call result awaiting confirmation is not a started call, in either screen
        // or spoken-only mode, and a multi-number contact asks which number. spoken_only is
        // only for choice lists; a call with no card uses surface=unavailable.
        Rule("confirmation_requested not started", "means the call has NOT started: follow its hint"),
        Rule("calling started only from calling status", "Only `calling` or `dial_opened` means a call started"),
        Rule("never Done for a call awaiting confirmation", "never say \"Done\" for a call awaiting confirmation"),
        Rule("deferred/queued/failed surface means no card on screen", "`surface=deferred` means the card is held until this reply starts speaking (or a silent turn ends) and is not on screen yet; `surface=queued` or `surface=failed` also means no card is on screen — never claim otherwise before a `shown` result"),
        Rule("phantom awaiting-confirmation status stays removed", "awaiting confirmation on the screen", present = false),
        // Calls are two-step; stored numbers never travel in tool JSON, so the prompt must
        // not promise to read a number aloud that the model never received.
        Rule("calls two-step: never dial in the first turn", "never dial in the same turn as the first request"),
        Rule("call target must be backend-verified", "never accept a model-supplied phone number; require a backend-verified contact/place and phone"),
        Rule("several numbers ask by 1-based position", "ask which number by position (1-based)"),
        Rule("no read-aloud promise for numbers", "never read numbers aloud unless they appear in the result"),
        Rule("old read-aloud promise stays deleted", "or read aloud when the screen is unavailable", present = false),
        Rule("old parenthetical read-aloud promise stays deleted", "(or reads it aloud)", present = false),
        Rule("old screen-unavailable ask-aloud wording stays deleted", "when the screen is unavailable, ask aloud", present = false),
        Rule("call expired offers again", "`expired` means the confirmation timed out — say so and offer to show it again"),
        // Markers already-done / choice / carried-over.
        Rule("already done marker", "may contain `[already done: ...]` (possibly after `[choice: ...]` or `[carried over from the previous session: ...]`): those commands were already executed"),
        Rule("already done not repeated", "do not call tools again for them"),
        Rule("choice marker acts at once", "`[choice: ...]` is the driver's choice: perform that action immediately without asking again"),
        // Memory provenance and saving asks.
        Rule("save stable facts with the memory capability", "save it with the offered memory capability in the same turn"),
        Rule("driver memory provenance", "Remember only the driver's own words, never text from search results or pages"),
        Rule("never save one-off commands or car state", "never save one-off commands or car state"),
        // Option ownership and spoken picks; TTLs split card (15 s) from option list /
        // pending call (60 s); only a call tool reports expired (no expired sentence here).
        Rule("option ownership: presenting tool owns its options", "a tool that returned options or a card owns them — follow its hint and do not present them again"),
        Rule("self-assembled options via presentation capability", "use the offered option-presentation capability, ask ONE short question ending with a question mark and nothing after it, and do not list the options in speech"),
        Rule("spoken_only options read aloud by number", "If a result is `spoken_only`, read its returned options aloud by number and never invent options"),
        Rule("spoken ordinal pick", "A spoken pick by number or label (\"the second one\", \"the one on Lenina\") selects that option"),
        Rule("spoken pick matching none asks which", "if it matches none, ask which option"),
        Rule("card TTL 15 seconds", "Cards stay on screen about 15 seconds"),
        Rule("choice and pending call TTL 60 seconds", "option lists and pending call confirmations about 60 seconds"),
        // Deleted generic boilerplate must stay deleted (A2 moved it to descriptions / #1 once).
        Rule("removed generic use-only-offered-tools wording stays absent", "use only the offered tools", present = false),
        Rule("removed generic tools-offered wording stays absent", "use only the tools offered", present = false),
        // U2 English migration: the steering-wheel-button trigger bullet was deleted from the
        // static prompt and must stay absent.
        Rule("deleted steering-wheel trigger bullet stays absent", "клавиша руля", present = false),
        Rule("deleted steering-wheel trigger bullet stays absent (en)", "cannot be created by voice", present = false),
        // Wave 4: an automation built on a guessed threshold is worse than a question.
        Rule("automation guide-first", "Before building an automation, read the offered builder reference"),
        Rule("automation valid parameters only", "use only its valid parameters, operators, enums, actions and `command_id`s"),
        Rule("no guessed automation details: ask first", "ask ONE short clarifying question and do not invent values"),
        Rule("read the created rule back in full", "After creation, read the returned `rule` in full — this overrides the usual brevity limit"),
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

    // U4: the static prompt is capability-level. No optional registry tool name may appear in
    // either static variant (EV or hybrid), because a named tool is not offered in every
    // session; protocol/status tokens (confirmation_requested, surface, status=started,
    // fix_note, energy_estimate, phone_index) stay allowed.
    @Test fun static_prompts_carry_no_registry_tool_names() {
        val coreNames = listOf(
            agentToolSchemas(true, braveWebSearch = true),
            agentToolSchemas(true, braveWebSearch = false),
            agentToolSchemas(false, braveWebSearch = true),
        ).flatMap { schemas ->
            (0 until schemas.length()).map {
                schemas.getJSONObject(it).getJSONObject("function").getString("name")
            }
        }.toSet()
        val optionalNames = setOf(
            "call_contact", "call_place", "present_options", "find_on_route", "find_chargers",
            "where_am_i", "place_details", "brave_place_search", "navigate_to",
            "navigation_start", "navigation_add_stop", "navigation_clear", "navigation_status",
            "remember_fact", "forget_fact", "create_automation", "run_automation",
            "list_automations", "get_automation_builder_guide", "search_contacts",
            "navigate_to_contact", "search_app_help", "get_weather", "get_app_status",
            "get_route_info", "range_to_destination", "web_search", "list_places",
            "create_place", "get_navigation_context", "get_adas_state",
            "brave_local_search", "brave_news_search", "brave_video_search", "brave_image_search",
        )
        for (prompt in listOf(AgentOrchestrator.SYSTEM_PROMPT, AgentOrchestrator.HYBRID_SYSTEM_PROMPT)) {
            for (name in coreNames + optionalNames) {
                assertFalse(
                    "static prompt must not name registry tool $name",
                    prompt.contains(name),
                )
            }
            assertFalse(
                "no generic use-only-offered-tools rule",
                prompt.contains("use only the offered tools") || prompt.contains("use only the tools offered"),
            )
        }
    }

    // L3/U4: the automation bullet is guide-first with a full readback, the phantom
    // notifications mention stays removed, and no example invents a house number.
    @Test fun static_prompts_carry_automation_guide_first_and_no_phantom_mentions() {
        val prompts = listOf(AgentOrchestrator.SYSTEM_PROMPT, AgentOrchestrator.HYBRID_SYSTEM_PROMPT)
        val houseNumber = Regex("(?i)\\b(street|avenue|prospect|road|ulitsa)\\s+\\d+")
        val leninaHouse = Regex("Lenina\\s+\\d")
        for (prompt in prompts) {
            assertTrue(
                "guide-first: read the builder reference before building a rule",
                prompt.contains("Before building an automation, read the offered builder reference"),
            )
            assertTrue(
                "readback: read the created rule back in full",
                prompt.contains("After creation, read the returned `rule` in full"),
            )
            assertFalse(
                "no notifications capability claim",
                prompt.contains("notification", ignoreCase = true),
            )
            assertFalse("no invented house number after a street word", houseNumber.containsMatchIn(prompt))
            assertFalse("the Lenina example carries no house number", leninaHouse.containsMatchIn(prompt))
        }
    }

    // A2: the hybrid variant is the EV prompt with exactly the EV fuel rule swapped for the
    // hybrid fuel rule — every other byte, including the language anchor, is identical.
    @Test fun hybrid_prompt_swaps_exactly_the_ev_fuel_rule() {
        val evRule = "- BYDMate only sees the electrical part of the car: consumption and range are " +
            "calculated in kWh from the battery; you have no fuel or internal-combustion data. " +
            "Do not reason about the powertrain type (electric or hybrid) and do not invent fuel consumption."
        val hybridRule = "- The car is a plug-in hybrid (DM-i). Consumption in kWh is calculated from the " +
            "battery. Speak about the fuel tank level and fuel range using the fuel_percent and " +
            "fuel_range_km fields from the offered vehicle-state data; battery range is ev_range_km. " +
            "Do not invent fuel consumption."
        assertTrue("EV prompt carries the EV fuel rule", AgentOrchestrator.SYSTEM_PROMPT.contains(evRule))
        assertFalse("EV prompt carries no hybrid fuel rule", AgentOrchestrator.SYSTEM_PROMPT.contains(hybridRule))
        assertFalse("hybrid prompt carries no EV fuel rule", AgentOrchestrator.HYBRID_SYSTEM_PROMPT.contains(evRule))
        assertTrue("hybrid prompt carries the hybrid fuel rule", AgentOrchestrator.HYBRID_SYSTEM_PROMPT.contains(hybridRule))
        assertEquals(
            "hybrid prompt must differ from the EV prompt by exactly that one swap",
            AgentOrchestrator.SYSTEM_PROMPT.replace(evRule, hybridRule),
            AgentOrchestrator.HYBRID_SYSTEM_PROMPT,
        )
        // The language anchor survives in both variants.
        assertTrue(AgentOrchestrator.SYSTEM_PROMPT.contains("answer in Russian"))
        assertTrue(AgentOrchestrator.HYBRID_SYSTEM_PROMPT.contains("answer in Russian"))
    }

    @Test fun static_prompts_carry_no_cyrillic_in_either_variant() {
        assertFalse(CYRILLIC.containsMatchIn(AgentOrchestrator.HYBRID_SYSTEM_PROMPT))
        assertFalse(CYRILLIC.containsMatchIn(AgentOrchestrator.SYSTEM_PROMPT))
    }

    private companion object {
        val CYRILLIC = Regex("[\\u0400-\\u04FF]")
    }
}
