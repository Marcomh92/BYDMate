package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchIndexTest {

    private fun assertMatchesSection(query: String, expected: SettingsSection) {
        val results = SettingsSearchIndex.search(query)
        assertTrue(
            "Expected section $expected for query '$query', got ${results.map { it.destination }}",
            results.any { it.destination.section == expected },
        )
        assertTrue(
            "Hidden SMART_HOME section leaked for query '$query'",
            results.none { it.destination.section == SettingsSection.SMART_HOME },
        )
    }

    private fun assertMatchesDestination(query: String, section: SettingsSection, subpage: String) {
        val expected = SettingsDestination(section = section, subpage = subpage)
        val results = SettingsSearchIndex.search(query)
        assertTrue(
            "Expected destination $expected for query '$query', got ${results.map { it.destination }}",
            results.any { it.destination == expected },
        )
        assertTrue(
            "Hidden SMART_HOME section leaked for query '$query'",
            results.none { it.destination.section == SettingsSection.SMART_HOME },
        )
    }

    @Test
    fun `settingsSection has exact 7 visible sections plus hidden SMART_HOME`() {
        val expectedOrder = listOf(
            SettingsSection.STATUS,
            SettingsSection.APPEARANCE,
            SettingsSection.CAR_TARIFFS,
            SettingsSection.ASSISTANT,
            SettingsSection.SCREENS_WIDGET,
            SettingsSection.DATA_SERVICES,
            SettingsSection.HELP_ABOUT,
            SettingsSection.SMART_HOME,
        )
        assertEquals(expectedOrder, SettingsSection.entries)
        assertEquals(7, SettingsSection.entries.count { it != SettingsSection.SMART_HOME })
    }

    @Test
    fun `entries cover all 7 visible sections and never include SMART_HOME`() {
        val entries: List<SettingsSearchEntry> = SettingsSearchIndex.entries
        assertTrue(entries.isNotEmpty())
        assertTrue(entries.none { it.destination.section == SettingsSection.SMART_HOME })

        val visibleSections = setOf(
            SettingsSection.STATUS,
            SettingsSection.APPEARANCE,
            SettingsSection.CAR_TARIFFS,
            SettingsSection.ASSISTANT,
            SettingsSection.SCREENS_WIDGET,
            SettingsSection.DATA_SERVICES,
            SettingsSection.HELP_ABOUT,
        )
        assertEquals(visibleSections, entries.map { it.destination.section }.toSet())

        val ids = entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(entries.all { it.id.isNotBlank() && it.titleRu.isNotBlank() && it.titleEn.isNotBlank() })
        assertTrue(entries.any { it.keywords.isNotEmpty() })

        val defaultDest = SettingsDestination(SettingsSection.APPEARANCE)
        assertNull(defaultDest.subpage)
    }

    @Test
    fun `blank query returns empty list and limit caps results`() {
        assertTrue(SettingsSearchIndex.search("").isEmpty())
        assertTrue(SettingsSearchIndex.search("   \t\n  ").isEmpty())
        assertTrue(SettingsSearchIndex.search("a", limit = 2).size <= 2)
        assertTrue(SettingsSearchIndex.search("a").size <= 12)
    }

    @Test
    fun `search is case-insensitive across Russian, English, and keywords`() {
        assertMatchesSection("ТЕМА", SettingsSection.APPEARANCE)
        assertMatchesSection("Theme", SettingsSection.APPEARANCE)
        assertMatchesDestination("ABRP", SettingsSection.DATA_SERVICES, "abrp")
        assertMatchesDestination("HuD", SettingsSection.SCREENS_WIDGET, "hud")
    }

    @Test
    fun `search resolves section queries for appearance, tariffs, status, assistant, and help`() {
        listOf("тема", "theme", "автомобиль", "силуэт", "car").forEach {
            assertMatchesSection(it, SettingsSection.APPEARANCE)
        }
        listOf("тариф", "tariff").forEach {
            assertMatchesSection(it, SettingsSection.CAR_TARIFFS)
        }
        listOf("монитор", "процессор", "adb", "лог").forEach {
            assertMatchesSection(it, SettingsSection.STATUS)
        }
        listOf("голос", "помощник", "voice").forEach {
            assertMatchesSection(it, SettingsSection.ASSISTANT)
        }
        listOf("обновлен", "верси", "справк").forEach {
            assertMatchesSection(it, SettingsSection.HELP_ABOUT)
        }
    }

    @Test
    fun `search resolves subpage queries for screens, widget, and data services`() {
        listOf("виджет", "белый список", "whitelist").forEach {
            assertMatchesDestination(it, SettingsSection.SCREENS_WIDGET, "widget")
        }
        listOf("приборка", "cluster").forEach {
            assertMatchesDestination(it, SettingsSection.SCREENS_WIDGET, "cluster")
        }
        listOf("hud", "проекц").forEach {
            assertMatchesDestination(it, SettingsSection.SCREENS_WIDGET, "hud")
        }
        listOf("слепые", "blind").forEach {
            assertMatchesDestination(it, SettingsSection.SCREENS_WIDGET, "blind_spot")
        }
        listOf("сплит", "разделен").forEach {
            assertMatchesDestination(it, SettingsSection.SCREENS_WIDGET, "split")
        }
        listOf("telegram", "телеграм").forEach {
            assertMatchesDestination(it, SettingsSection.DATA_SERVICES, "telegram")
        }
        assertMatchesDestination("abrp", SettingsSection.DATA_SERVICES, "abrp")
        listOf("вебхук", "webhook").forEach {
            assertMatchesDestination(it, SettingsSection.DATA_SERVICES, "webhook")
        }
        listOf("бэкап", "пресет", "backup").forEach {
            assertMatchesDestination(it, SettingsSection.DATA_SERVICES, "backup")
        }
    }

    @Test
    fun `search resolves brave key and places queries to the assistant section`() {
        listOf("brave", "exa", "места по пути", "web_search").forEach {
            assertMatchesSection(it, SettingsSection.ASSISTANT)
        }
    }

    // U1: the dedicated place_details toggle row is retired — no entry is keyed to the
    // legacy toggle, while place queries still resolve to the assistant search/keys entry
    // (which carries the poi_source/backend keywords).
    @Test
    fun `search resolves place queries to the assistant section with no toggle entry`() {
        listOf(
            "place_details",
            "place details",
            "подробности о месте",
            "детали места",
            "карточка места",
        ).forEach {
            assertMatchesSection(it, SettingsSection.ASSISTANT)
        }
        val toggleEntries = SettingsSearchIndex.entries.filter {
            it.id.contains("place_details_enabled") || (it.id.contains("toggle") && it.id.contains("place"))
        }
        assertTrue(
            "no dedicated place-details toggle entry may remain, found: ${toggleEntries.map { it.id }}",
            toggleEntries.isEmpty(),
        )
        assertFalse(
            "the legacy toggle key must not be a search entry id",
            SettingsSearchIndex.entries.any { it.id == "place_details_enabled" },
        )
    }

    @Test
    fun `search never leaks hidden SMART_HOME section`() {
        listOf("smart", "smart home", "умный дом", "алиса", "alice", "a", "е", "о").forEach { query ->
            val results = SettingsSearchIndex.search(query, limit = 100)
            assertTrue(
                "Hidden SMART_HOME section returned for query '$query'",
                results.none { it.destination.section == SettingsSection.SMART_HOME },
            )
        }
    }

    // --- P5 (Section 4.20): new assistant rows and memory deep links ---

    private fun entryById(id: String): SettingsSearchEntry =
        SettingsSearchIndex.entries.single { it.id == id }

    private fun assertSearchFinds(query: String, expectedId: String) {
        val results = SettingsSearchIndex.search(query)
        assertTrue(
            "Expected entry $expectedId for query '$query', got ${results.map { it.id }}",
            results.any { it.id == expectedId },
        )
    }

    @Test
    fun `p5 connection rows deep-link to the assistant connection subpage`() {
        val connection = SettingsDestination(
            SettingsSection.ASSISTANT,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_CONNECTION,
        )
        assertEquals(connection, entryById("assistant_google_model").destination)
        assertEquals(connection, entryById("assistant_reasoning_effort").destination)
        assertEquals(connection, entryById("assistant_search").destination)
    }

    @Test
    fun `p5 voice rows deep-link to the assistant voice subpage`() {
        val voice = SettingsDestination(SettingsSection.ASSISTANT, SettingsSearchIndex.SUBPAGE_ASSISTANT_VOICE)
        assertEquals(voice, entryById("assistant_elevenlabs").destination)
        assertEquals(voice, entryById("assistant_tts_model").destination)
    }

    @Test
    fun `p5 memory rows deep-link to the assistant memory subpage`() {
        val memory = SettingsDestination(SettingsSection.ASSISTANT, SettingsSearchIndex.SUBPAGE_ASSISTANT_MEMORY)
        listOf(
            "assistant_memory",
            "assistant_memory_places",
            "assistant_memory_facts",
            "assistant_memory_proactive",
            "assistant_memory_forget",
        ).forEach { id ->
            assertEquals("destination of $id", memory, entryById(id).destination)
        }
        assertSearchFinds("forget everything", "assistant_memory_forget")
        assertSearchFinds("Memory: Home and Work", "assistant_memory_places")
    }

    @Test
    fun `p5 conversation cards and calls rows land on the assistant root page`() {
        val root = SettingsDestination(SettingsSection.ASSISTANT)
        listOf(
            "assistant_idle_minutes",
            "assistant_follow_up",
            "assistant_wait_cue",
            "assistant_reply_style",
            "assistant_earlier_today",
            "assistant_cards",
            "assistant_card_seconds",
            "assistant_card_text_size",
            "assistant_card_position",
            "assistant_confirm_all_calls",
            "assistant_announce_calls",
            "assistant_capture_navigator_text",
        ).forEach { id ->
            val entry = entryById(id)
            assertEquals("destination of $id", root, entry.destination)
            assertNull("subpage of $id", entry.destination.subpage)
        }
    }

    @Test
    fun `p5 rows are findable by their english and russian titles and keywords`() {
        assertSearchFinds("gemini-3.5-flash-lite", "assistant_google_model")
        assertSearchFinds("reasoning", "assistant_reasoning_effort")
        assertSearchFinds("Глубина размышления", "assistant_reasoning_effort")
        assertSearchFinds("follow-up", "assistant_follow_up")
        assertSearchFinds("Слушать после ответа", "assistant_follow_up")
        assertSearchFinds("wait cue", "assistant_wait_cue")
        assertSearchFinds("Always confirm calls", "assistant_confirm_all_calls")
        assertSearchFinds("Earlier today", "assistant_earlier_today")
        assertSearchFinds("Card text size", "assistant_card_text_size")
        assertSearchFinds("Card position", "assistant_card_position")
        assertSearchFinds("announce calls", "assistant_announce_calls")
        assertSearchFinds("Capture navigation texts", "assistant_capture_navigator_text")
        assertSearchFinds("dump", "assistant_capture_navigator_text")
    }

    @Test
    fun `assistant card position entry lands on the assistant root page like card text size`() {
        val entry = entryById("assistant_card_position")
        val root = SettingsDestination(SettingsSection.ASSISTANT)
        assertEquals(root, entry.destination)
        assertNull("subpage of assistant_card_position", entry.destination.subpage)
        assertEquals(entryById("assistant_card_text_size").destination, entry.destination)
        assertEquals("Card position", entry.titleEn)
        assertEquals(
            "\u041f\u043e\u043b\u043e\u0436\u0435\u043d\u0438\u0435 \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0438",
            entry.titleRu,
        )
        assertTrue(
            "keywords of assistant_card_position: ${entry.keywords}",
            entry.keywords.containsAll(listOf("position", "placement", "below", "above", "left", "right")),
        )
        assertTrue(
            "russian keywords of assistant_card_position: ${entry.keywords}",
            entry.keywords.containsAll(
                listOf(
                    "\u043f\u043e\u043b\u043e\u0436\u0435\u043d\u0438\u0435",
                    "\u043f\u043e\u0437\u0438\u0446\u0438\u044f",
                    "\u0440\u0430\u0441\u043f\u043e\u043b\u043e\u0436\u0435\u043d\u0438\u0435",
                    "\u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0430",
                    "\u0441\u043d\u0438\u0437\u0443",
                    "\u0441\u0432\u0435\u0440\u0445\u0443",
                    "\u0441\u043b\u0435\u0432\u0430",
                    "\u0441\u043f\u0440\u0430\u0432\u0430",
                ),
            ),
        )
    }

    @Test
    fun `card position is findable by english titles keywords and option names`() {
        // The exact "Card position" title query already lives in the P5 findability list above.
        listOf("card position", "position", "placement", "below", "above", "left", "right").forEach {
            assertSearchFinds(it, "assistant_card_position")
        }
    }

    @Test
    fun `card position is findable by russian title and option keywords`() {
        assertSearchFinds(
            "\u043f\u043e\u043b\u043e\u0436\u0435\u043d\u0438\u0435 \u043a\u0430\u0440\u0442\u043e\u0447\u043a\u0438",
            "assistant_card_position",
        )
        assertSearchFinds("\u0441\u043d\u0438\u0437\u0443", "assistant_card_position")
        assertSearchFinds("\u0441\u0432\u0435\u0440\u0445\u0443", "assistant_card_position")
        assertSearchFinds("\u0441\u043b\u0435\u0432\u0430", "assistant_card_position")
        assertSearchFinds("\u0441\u043f\u0440\u0430\u0432\u0430", "assistant_card_position")
    }

    @Test
    fun `opencode go is findable and hidden chirp is not offered by search`() {
        assertSearchFinds("opencode", "assistant_opencode_go")
        assertSearchFinds("opencode go", "assistant_opencode_go")
        // Chirp 3: HD is hidden (Cloud TTS refuses API keys): no entry may lead to it.
        assertTrue(SettingsSearchIndex.entries.none { it.id == "assistant_chirp" })
        for (query in listOf("chirp", "chirp 3: hd", "cloud tts")) {
            assertTrue("'$query' must not find a chirp entry", SettingsSearchIndex.search(query).none { it.id.contains("chirp") })
        }
        assertEquals(
            SettingsDestination(
                SettingsSection.ASSISTANT,
                SettingsSearchIndex.SUBPAGE_ASSISTANT_CONNECTION,
            ),
            entryById("assistant_opencode_go").destination,
        )
    }

    @Test
    fun `every assistant entry names a real assistant subpage or the root`() {
        val validSubpages = setOf(
            null,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_LANGUAGE,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_CONNECTION,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_VOICE,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_BUTTON,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_MEMORY,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_MORE,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_STT,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_PHONE_LINK,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_CALENDAR,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_MESSAGES,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_MUTED_CHATS,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_CALLS,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_PROACTIVE,
        )
        val assistantEntries = SettingsSearchIndex.entries.filter {
            it.destination.section == SettingsSection.ASSISTANT
        }
        assertTrue(assistantEntries.isNotEmpty())
        assistantEntries.forEach { entry ->
            assertTrue(
                "${entry.id} points at unknown subpage ${entry.destination.subpage}",
                entry.destination.subpage in validSubpages,
            )
            assertTrue("${entry.id} has blank titles", entry.titleRu.isNotBlank() && entry.titleEn.isNotBlank())
            assertTrue("${entry.id} has no keywords", entry.keywords.isNotEmpty())
        }
        // The deep-linked subpages must actually be reachable from the index (no dead constants).
        listOf(
            SettingsSearchIndex.SUBPAGE_ASSISTANT_CONNECTION,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_VOICE,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_MEMORY,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_STT,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_PHONE_LINK,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_CALENDAR,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_MESSAGES,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_MUTED_CHATS,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_CALLS,
            SettingsSearchIndex.SUBPAGE_ASSISTANT_PROACTIVE,
        ).forEach { subpage ->
            assertTrue(
                "no entry reaches subpage $subpage",
                assistantEntries.any { it.destination.subpage == subpage },
            )
        }
    }

    @Test
    fun `STT offline and online entries lead to the assistant_stt subpage`() {
        for (id in listOf("assistant_stt_offline", "assistant_stt_online")) {
            assertEquals(
                SettingsDestination(
                    SettingsSection.ASSISTANT,
                    SettingsSearchIndex.SUBPAGE_ASSISTANT_STT,
                ),
                entryById(id).destination,
            )
        }
        assertTrue(SettingsSearchIndex.search("stt").any { it.id == "assistant_stt_offline" })
        assertTrue(SettingsSearchIndex.search("whisper").isNotEmpty())
    }

    // --- P14-U1 (Assistant v3, Section 4.13): phone link, calendar, messages, calls, proactive ---

    @Test
    fun `v3 root entries deep-link to their assistant subpages`() {
        val expected = mapOf(
            "assistant_phone_link" to SettingsSearchIndex.SUBPAGE_ASSISTANT_PHONE_LINK,
            "assistant_calendar" to SettingsSearchIndex.SUBPAGE_ASSISTANT_CALENDAR,
            "assistant_messages" to SettingsSearchIndex.SUBPAGE_ASSISTANT_MESSAGES,
            "assistant_calls" to SettingsSearchIndex.SUBPAGE_ASSISTANT_CALLS,
            "assistant_proactive" to SettingsSearchIndex.SUBPAGE_ASSISTANT_PROACTIVE,
        )
        expected.forEach { (id, subpage) ->
            assertEquals(
                "destination of $id",
                SettingsDestination(SettingsSection.ASSISTANT, subpage),
                entryById(id).destination,
            )
        }
    }

    @Test
    fun `v3 rows are findable by their english titles`() {
        assertSearchFinds("phone link", "assistant_phone_link")
        assertSearchFinds("pair phone", "assistant_phone_link_pair")
        assertSearchFinds("unpair phone", "assistant_phone_link_unpair")
        assertSearchFinds("Calendar & reminders", "assistant_calendar")
        assertSearchFinds("Visible calendars", "assistant_calendar_visible")
        assertSearchFinds("Reminder lead time", "assistant_calendar_reminder_minutes")
        assertSearchFinds("Messages", "assistant_messages")
        assertSearchFinds("Message apps", "assistant_messages_apps")
        assertSearchFinds("Hide one-time codes", "assistant_messages_mask_codes")
        assertSearchFinds("Calls", "assistant_calls")
        assertSearchFinds("Missed-call strip", "assistant_calls_missed_strip")
        assertSearchFinds("Answer calls by voice", "assistant_calls_voice_answer")
        assertSearchFinds("Proactive assistant", "assistant_proactive")
        assertSearchFinds("Running late", "assistant_proactive_late")
        assertSearchFinds("Arrival summary", "assistant_proactive_arrival_summary")
    }

    @Test
    fun `the longer wait and spoken offer rows are findable and open the page that holds them`() {
        assertSearchFinds("Wait longer for an answer", "assistant_question_long_wait")
        assertSearchFinds("Tell driver and passenger apart", "assistant_speaker_seats")
        assertSearchFinds("Ask aloud whether to read a message", "assistant_messages_offer_aloud")
        assertEquals(
            SettingsDestination(SettingsSection.ASSISTANT),
            entryById("assistant_question_long_wait").destination,
        )
        assertEquals(
            SettingsDestination(SettingsSection.ASSISTANT, SettingsSearchIndex.SUBPAGE_ASSISTANT_MESSAGES),
            entryById("assistant_messages_offer_aloud").destination,
        )
    }

    @Test
    fun `message text and mute entries are found in english and russian and open their page`() {
        val messages = SettingsSearchIndex.SUBPAGE_ASSISTANT_MESSAGES
        val muted = SettingsSearchIndex.SUBPAGE_ASSISTANT_MUTED_CHATS
        val expected = listOf(
            // id, page, English title, Russian title
            listOf(
                "assistant_messages_text_display",
                messages,
                "Show message text",
                "\u041f\u043e\u043a\u0430\u0437\u044b\u0432\u0430\u0442\u044c \u0442\u0435\u043a\u0441\u0442 " +
                    "\u0441\u043e\u043e\u0431\u0449\u0435\u043d\u0438\u0439",
            ),
            listOf(
                "assistant_messages_muted_chats",
                muted,
                "Muted chats",
                "\u0417\u0430\u0433\u043b\u0443\u0448\u0451\u043d\u043d\u044b\u0435 \u0447\u0430\u0442\u044b",
            ),
            listOf(
                "assistant_messages_mute_catch_up",
                muted,
                "Show messages after a mute",
                "\u041f\u043e\u043a\u0430\u0437\u044b\u0432\u0430\u0442\u044c " +
                    "\u0441\u043e\u043e\u0431\u0449\u0435\u043d\u0438\u044f \u043f\u043e\u0441\u043b\u0435 " +
                    "\u043e\u0442\u043a\u043b\u044e\u0447\u0435\u043d\u0438\u044f \u0437\u0432\u0443\u043a\u0430",
            ),
        )
        for (entry in expected) {
            val (id, page) = entry
            entry.drop(2).forEach { title -> assertSearchFinds(title, id) }
            assertEquals(SettingsDestination(SettingsSection.ASSISTANT, page), entryById(id).destination)
        }
    }

    @Test
    fun `the audio monitor is findable in both languages and opens the additional page`() {
        assertSearchFinds("Audio and voice monitoring", "assistant_audio_monitor")
        // "Monitoring zvuka i golosa"
        assertSearchFinds(
            "\u041c\u043e\u043d\u0438\u0442\u043e\u0440\u0438\u043d\u0433 \u0437\u0432\u0443\u043a\u0430 " +
                "\u0438 \u0433\u043e\u043b\u043e\u0441\u0430",
            "assistant_audio_monitor",
        )
        assertEquals(
            SettingsDestination(SettingsSection.ASSISTANT, SettingsSearchIndex.SUBPAGE_ASSISTANT_MORE),
            entryById("assistant_audio_monitor").destination,
        )
    }

    @Test
    fun `channel volumes is findable in both languages and opens the additional page`() {
        assertSearchFinds("Channel volumes", "assistant_channel_volumes")
        // "Gromkost kanalov"
        assertSearchFinds(
            "\u0413\u0440\u043e\u043c\u043a\u043e\u0441\u0442\u044c \u043a\u0430\u043d\u0430\u043b\u043e\u0432",
            "assistant_channel_volumes",
        )
        assertEquals(
            SettingsDestination(SettingsSection.ASSISTANT, SettingsSearchIndex.SUBPAGE_ASSISTANT_MORE),
            entryById("assistant_channel_volumes").destination,
        )
    }

    @Test
    fun `v3 root entries are findable by their russian titles`() {
        // "Privyazka telefona (phone link)"
        assertSearchFinds(
            "\u041f\u0440\u0438\u0432\u044f\u0437\u043a\u0430 \u0442\u0435\u043b\u0435\u0444\u043e\u043d\u0430",
            "assistant_phone_link",
        )
        // "Kalendar i napominaniya (calendar and reminders)"
        assertSearchFinds(
            "\u041a\u0430\u043b\u0435\u043d\u0434\u0430\u0440\u044c \u0438 \u043d\u0430\u043f\u043e\u043c\u0438\u043d\u0430\u043d\u0438\u044f",
            "assistant_calendar",
        )
        // "Soobshcheniya (messages)"
        assertSearchFinds("\u0441\u043e\u043e\u0431\u0449\u0435\u043d\u0438\u044f", "assistant_messages")
        // "Zvonki (calls)"
        assertSearchFinds("\u0437\u0432\u043e\u043d\u043a\u0438", "assistant_calls")
        // "Initsiativnyy pomoshchnik (proactive assistant)"
        assertSearchFinds(
            "\u0418\u043d\u0438\u0446\u0438\u0430\u0442\u0438\u0432\u043d\u044b\u0439 \u043f\u043e\u043c\u043e\u0449\u043d\u0438\u043a",
            "assistant_proactive",
        )
    }
}
