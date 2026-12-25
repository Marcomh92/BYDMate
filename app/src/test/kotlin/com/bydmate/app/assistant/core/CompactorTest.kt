package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic compaction digests (Section 4.14): exchanges, refs, open items, memory deltas. */
class CompactorTest {

    private fun fixtureWithConversation(): RunnerFixture {
        val fixture = RunnerFixture(realTools(FakePorts()))
        fixture.store.acquire(fixture.mono.nowMs())
        return fixture
    }

    private fun user(driverText: String) =
        LlmMessage.User("<context time=\"x\"/>\n<driver>$driverText</driver>")

    @Test
    fun `digest replaces the show_card exchange with the phone-content marker`() {
        // D-9: show_card is a PHONE-origin tool (PhoneContentPolicy.toolContentOrigin), so the
        // whole exchange flushes as the marker and neither the question nor the final reply
        // text reaches the digest.
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        val ref = conversation.entityStore.allocate(EntityKind.PLACE)
        conversation.entityStore.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake", turnId = 1L),
                name = "Albert Heijn Damrak",
                address = "Damrak 70, Amsterdam",
                phone = "+31 20 555 0102",
                openNow = true,
            ),
        )
        conversation.presentationLog.recordCard(ref, turnId = 1L, atMs = 1_000L)
        conversation.append(
            listOf(
                user("Is the Albert Heijn on Damrak open?"),
                LlmMessage.Assistant(
                    content = "Yes, until ten.",
                    toolCalls = listOf(LlmToolCall("c1", "show_card", """{"ref":"p1"}""")),
                ),
                LlmMessage.Tool("c1", """{"ok":true,"status":"staged","card":"k4"}"""),
                LlmMessage.User(ContextAssembler.TIME_UP_NOTE),
                LlmMessage.Assistant(content = "Yes, until ten, six minutes away.", toolCalls = emptyList()),
            ),
        )

        val digest = Compactor().digest(conversation)

        assertTrue("the marker stands in for the whole exchange: $digest", digest.contains(PhoneContentPolicy.OMITTED))
        assertFalse("the driver question never reaches the digest: $digest", digest.contains("Is the Albert Heijn on Damrak open?"))
        assertFalse("the final reply text is omitted too: $digest", digest.contains("six minutes away"))
        assertFalse("the entity name never reaches the persisted digest: $digest", digest.contains("Albert Heijn Damrak"))
        assertFalse("the deadline note never becomes the answer", digest.contains("you: \"Time is up"))
    }

    @Test
    fun `digest carries this conversation memory changes`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        conversation.append(listOf(user("My wife is Anna"), LlmMessage.Assistant("Noted.")))
        conversation.recordMemoryChange("Saved fact m5: Wife: Anna")

        val digest = Compactor().digest(conversation)

        assertTrue(digest.contains("Memory changes in this conversation:"))
        assertTrue(digest.contains("Saved fact m5: Wife: Anna"))
    }

    @Test
    fun `digest lists a pending confirmation as an open item`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        val ref = conversation.entityStore.allocate(EntityKind.PLACE)
        conversation.entityStore.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake", turnId = 1L),
                name = "Albert Heijn Damrak",
                address = "Damrak 70, Amsterdam",
                phone = "+31 20 555 0102",
            ),
        )
        conversation.gate.check(
            com.bydmate.app.assistant.safety.SensitiveActionKind.CALL,
            com.bydmate.app.assistant.safety.ActionTarget.Entity(ref),
            com.bydmate.app.assistant.safety.GateContext(
                origin = com.bydmate.app.assistant.safety.ActionOrigin.VOICE,
                turnId = 1L,
            ),
        )
        conversation.append(listOf(user("call them"), LlmMessage.Assistant("Call Albert Heijn Damrak?")))

        val digest = Compactor().digest(conversation)

        assertTrue(digest.contains("Open items:"))
        assertTrue(digest.contains("confirmation pending for call p1"))
    }

    // M2: the digest is persisted, and a card's title and rows can quote an invitation or a contact.
    @Test
    fun `digest names a visible card by id and kind only`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        conversation.append(listOf(user("when do I leave"), LlmMessage.Assistant("At five.")))
        val card = VisibleCard(
            id = "k4",
            kind = VisibleCardKind.LIST,
            title = "Leave for Dr. Jansen",
            options = listOf(VisibleOption(1, "Femke de Boer")),
        )

        val digest = Compactor().digest(conversation, card)

        assertTrue(digest, digest.contains("visible card k4 list"))
        assertFalse("card title persisted: $digest", digest.contains("Jansen"))
        assertFalse("card option persisted: $digest", digest.contains("Femke"))
    }

    @Test
    fun `digest of an untouched conversation is empty`() {
        val fixture = fixtureWithConversation()
        assertEquals("", Compactor().digest(fixture.store.current()!!))
    }

    @Test
    fun `compaction triggers past fifty messages or forty kilobytes`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        assertFalse(Compactor().shouldCompact(conversation))
        repeat(50) { index ->
            conversation.append(LlmMessage.User("message $index"))
        }
        assertFalse("exactly fifty messages do not compact yet", Compactor().shouldCompact(conversation))
        conversation.append(LlmMessage.User("message 51"))
        assertTrue(Compactor().shouldCompact(conversation))
    }

    @Test
    fun `compaction triggers on forty kilobytes below the message limit`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        conversation.append(LlmMessage.User("x".repeat(21_000)))
        assertFalse("one 21 KB message stays under the byte limit", Compactor().shouldCompact(conversation))
        conversation.append(LlmMessage.User("x".repeat(21_000)))
        assertTrue(Compactor().shouldCompact(conversation))
    }

    @Test
    fun `exchange clipping bounds a very long answer`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        conversation.append(
            listOf(
                user("tell me everything"),
                LlmMessage.Assistant(content = "word ".repeat(200)),
            ),
        )
        val digest = Compactor().digest(conversation)
        assertTrue(digest.length < 1_200)
        assertTrue(digest.contains("tell me everything"))
    }

    // --- B6: tainted and unspoken text never reaches a digest -----------------------

    @Test
    fun `exchanges skip a turn tainted by a web_search call`() {
        val history = listOf(
            user("search the roadworks"),
            LlmMessage.Assistant(
                content = "Checking the web.",
                toolCalls = listOf(LlmToolCall("c1", "web_search", """{"query":"roadworks"}""")),
            ),
            LlmMessage.Tool("c1", """{"ok":true,"status":"results","untrusted":true}"""),
            LlmMessage.Assistant(content = "Roadworks everywhere."),
            user("hello"),
            LlmMessage.Assistant(content = "Hi there."),
        )

        assertEquals(listOf(Exchange("hello", "Hi there.")), Compactor().exchanges(history))
    }

    @Test
    fun `exchanges skip a turn whose tool result is untrusted`() {
        val history = listOf(
            user("check that place"),
            LlmMessage.Assistant(
                content = null,
                toolCalls = listOf(LlmToolCall("c1", "place_details", """{"query":"Jumbo"}""")),
            ),
            LlmMessage.Tool("c1", """{"ok":true,"status":"found","untrusted":true}"""),
            LlmMessage.Assistant(content = "Poisoned answer."),
        )

        assertTrue("the tainted exchange is dropped entirely", Compactor().exchanges(history).isEmpty())
        assertEquals(null, Compactor().lastExchange(history))
    }

    @Test
    fun `unspoken partial text is never the answer but a later spoken reply is`() {
        val withLaterReply = listOf(
            user("anything?"),
            LlmMessage.Assistant(content = "Draft partial", spoken = false),
            LlmMessage.Assistant(content = "Real answer."),
        )
        assertEquals(
            listOf(Exchange("anything?", "Real answer.")),
            Compactor().exchanges(withLaterReply),
        )

        val onlyPartial = listOf(
            user("anything?"),
            LlmMessage.Assistant(content = "Draft partial", spoken = false),
        )
        assertEquals(null, Compactor().lastExchange(onlyPartial))
        val fixture = fixtureWithConversation()
        fixture.store.current()!!.append(onlyPartial)
        assertFalse(Compactor().digest(fixture.store.current()!!).contains("Draft partial"))
    }

    @Test
    fun `lead-in text beside a non-final tool call is not the answer`() {
        val history = listOf(
            user("is the Jumbo open?"),
            LlmMessage.Assistant(
                content = "Let me check.",
                toolCalls = listOf(LlmToolCall("c1", "place_details", """{"query":"Jumbo"}""")),
            ),
            LlmMessage.Tool("c1", """{"ok":true,"status":"found"}"""),
            LlmMessage.Assistant(content = "Yes, until ten."),
        )

        assertEquals(
            listOf(Exchange("is the Jumbo open?", "Yes, until ten.")),
            Compactor().exchanges(history),
        )
    }

    @Test
    fun `final tool text with a non-terminal result is not treated as spoken`() {
        // Parity with TurnRunner: needs_confirmation, choose_number, multiple,
        // contacts_loading (D1.4), needs_final_destination (D2.6) and any blocked_* result
        // mean the model got another round, so the text beside the call was never spoken
        // even when the tool result itself is ok.
        for (status in listOf("needs_confirmation", "choose_number", "multiple", "contacts_loading", "needs_final_destination", "blocked_untrusted", "blocked_anything")) {
            val history = listOf(
                user("call them"),
                LlmMessage.Assistant(
                    content = "Shown text.",
                    toolCalls = listOf(LlmToolCall("c1", "show_card", """{"ref":"p1"}""")),
                ),
                LlmMessage.Tool("c1", """{"ok":true,"status":"$status"}"""),
            )
            // D-9: show_card is PHONE-origin, so the exchange flushes as the marker
            // whatever the result status — the shown text is never the recorded answer.
            assertEquals(
                "$status must not count as a spoken final reply",
                listOf(Exchange(PhoneContentPolicy.OMITTED, PhoneContentPolicy.OMITTED, phoneContent = true)),
                Compactor().exchanges(history),
            )
        }
    }

    @Test
    fun `unspoken final tool text stays unspoken even on a terminal result`() {
        val history = listOf(
            user("show the place"),
            LlmMessage.Assistant(
                content = "Shown text.",
                toolCalls = listOf(LlmToolCall("c1", "show_card", """{"ref":"p1"}""")),
                spoken = false,
            ),
            LlmMessage.Tool("c1", """{"ok":true,"status":"staged"}"""),
        )

        // D-9: show_card is PHONE-origin, so even the unspoken text flushes as the marker;
        // the marker is non-blank, so it is also the last exchange (EarlierTodayStore drops
        // OMITTED entries, so nothing reaches the earlier-today digest).
        assertEquals(
            listOf(Exchange(PhoneContentPolicy.OMITTED, PhoneContentPolicy.OMITTED, phoneContent = true)),
            Compactor().exchanges(history),
        )
        assertEquals(
            Exchange(PhoneContentPolicy.OMITTED, PhoneContentPolicy.OMITTED, phoneContent = true),
            Compactor().lastExchange(history),
        )
    }

    @Test
    fun `driver action turn is kept as its own exchange`() {
        val history = listOf(
            user("first question"),
            LlmMessage.Assistant(content = "First answer."),
            LlmMessage.User("""<driver_action card="k3" button="Navigate" result="failed: navigator_not_installed"/>"""),
            LlmMessage.Assistant(content = "Navigation is unavailable."),
        )

        assertEquals(
            listOf(
                Exchange("first question", "First answer."),
                Exchange("card button Navigate: failed: navigator_not_installed", "Navigation is unavailable."),
            ),
            Compactor().exchanges(history),
        )
    }

    // --- Parity: Compactor policy facts versus the real tool registry ---------------

    @Test
    fun `compactor policy facts match the real tool registry`() {
        val tools = realTools(FakePorts())
        val finalWhenOk = tools.filter { it.policy.finalWhenOk }.map { it.name }.toSet()
        val untrusted = tools.filter { it.policy.untrustedOutput }.map { it.name }.toSet()

        // finalWhenOk is the exact set Compactor hard-codes (it has no registry): if that
        // tool policy changes, this test forces the compactor list to change with it.
        assertEquals(
            setOf("show_card", "show_list", "show_info", "close_card", "remember", "forget", "end_conversation"),
            finalWhenOk,
        )
        // The static untrustedOutput set is NOT Compactor's skip set: the mixed tools
        // calendar/messages are statically untrusted (most-restrictive for pre-taint).
        // Under OPN-3/D-9 Compactor no longer taints by tool name (the old
        // UNTRUSTED_TOOLS={web_search} is gone): taint follows the result's mark
        // (untrusted:true ⇒ THIRD_PARTY), which every real web_search success payload
        // carries — see spokenFinalHistory.
        assertEquals(setOf("web_search", "calendar", "messages"), untrusted)

        // Behavioural side: every final-when-ok tool counts as a spoken final reply on a
        // terminal ok result, and no other tool does. D-9 exception: show_card/show_list/
        // show_info are PHONE-origin, so their exchange is replaced by the marker.
        for (name in finalWhenOk) {
            val history = spokenFinalHistory(name)
            val expected = if (name in setOf("show_card", "show_list", "show_info")) {
                PhoneContentPolicy.OMITTED
            } else {
                "Shown."
            }
            assertEquals("$name is a spoken final tool", expected, Compactor().exchanges(history).single().answer)
        }
        for (tool in tools.filter { !it.policy.finalWhenOk }) {
            val exchanges = Compactor().exchanges(spokenFinalHistory(tool.name))
            if (tool.name == "web_search") {
                // spokenFinalHistory mirrors the real WebSearchTool, whose every success
                // payload carries untrusted:true — that mark (not the tool name, OPN-3)
                // taints the whole exchange.
                assertTrue("web_search taints its whole exchange", exchanges.isEmpty())
                val unmarked = listOf(
                    user("do it"),
                    LlmMessage.Assistant(
                        content = "Shown.",
                        toolCalls = listOf(LlmToolCall("c1", "web_search", """{}""")),
                    ),
                    LlmMessage.Tool("c1", """{"ok":true,"status":"staged"}"""),
                )
                assertEquals(
                    "an unmarked web_search result does not taint by name (OPN-3)",
                    listOf(Exchange("do it", "")),
                    Compactor().exchanges(unmarked),
                )
            } else if (tool.name in setOf(
                    "calendar", "calendar_change", "messages", "send_message", "call_history",
                    "confirm", "contact_details", "contacts", "call",
                )) {
                // D-9: every phone-backed tool origin (PhoneContentPolicy.toolContentOrigin)
                // replaces the exchange by the marker, never the spoken text — regardless of
                // action or payload shape.
                assertEquals(
                    "${tool.name} is not a spoken final tool",
                    PhoneContentPolicy.OMITTED,
                    exchanges.single().answer,
                )
            } else {
                assertEquals("${tool.name} is not a spoken final tool", "", exchanges.single().answer)
            }
        }
    }

    private fun spokenFinalHistory(toolName: String): List<LlmMessage> {
        // Mirror the real tools' payloads: WebSearchTool.results() always carries
        // untrusted:true, and Compactor taints by that result mark (OPN-3), not by name.
        val result = if (toolName == "web_search") {
            """{"ok":true,"status":"staged","untrusted":true}"""
        } else {
            """{"ok":true,"status":"staged"}"""
        }
        return listOf(
            user("do it"),
            LlmMessage.Assistant(
                content = "Shown.",
                toolCalls = listOf(LlmToolCall("c1", toolName, """{}""")),
            ),
            LlmMessage.Tool("c1", result),
        )
    }
}
