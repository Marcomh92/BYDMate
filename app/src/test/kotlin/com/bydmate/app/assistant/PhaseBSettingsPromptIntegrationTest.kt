package com.bydmate.app.assistant

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase B Stage C integration (B5 + B6 + B2 `set_place{here}`): settings reaching the actual
 * prompt the engine sends, and prompt/digest hygiene observed in recorded LLM requests rather
 * than in unit-level assemblers.
 *
 * `AssistantSettingsTest` / `ConversationStoreTest` pin the signature and the rebuild, and
 * `CompactorTest` pins exchange filtering on synthetic histories. What they do not prove is the
 * composition through `TurnRunner`: persona/name/gender landing in the sent System[1] and
 * staying byte-stable inside a session, the sent System[0] holding its size budget, a read
 * batch's results (and the `multiple` hints) reaching round two with no false "skipped",
 * earlier-today digests of conversations ending tainted or unspoken staying out of the next
 * prompt while clean and driver-action endings survive, and `set_place{here}` saving only a
 * live fix.
 */
class PhaseBSettingsPromptIntegrationTest {

    private fun systemAt(fixture: RunnerFixture, requestIndex: Int, systemIndex: Int): String =
        (fixture.llm.requestAt(requestIndex).messages[systemIndex] as LlmMessage.System).content

    /** Expires the live conversation past the idle window, then runs one scripted text turn in the next. */
    private suspend fun expireIntoNextTurn(fixture: RunnerFixture, reply: String, utterance: String) {
        fixture.advanceAll(600_001L)
        fixture.llm.enqueueText(reply)
        fixture.runner.run(TurnInput.voice(utterance))
    }

    /** Commits one already-formed exchange to the live conversation, as TurnRunner/CardActionRunner would. */
    private fun appendExchange(fixture: RunnerFixture, userContent: String, answer: String, spoken: Boolean = true) {
        val conversation = fixture.store.current()!!
        conversation.append(LlmMessage.User(userContent))
        conversation.append(LlmMessage.Assistant(content = answer, spoken = spoken))
    }

    private fun toolContentsAt(fixture: RunnerFixture, requestIndex: Int): String =
        fixture.llm.requestAt(requestIndex).messages
            .filterIsInstance<LlmMessage.Tool>()
            .joinToString("\n") { it.content }

    @Test
    fun `persona name and gender reach the sent System1 byte-stable in-session and rebuild on the next conversation`() = runTest {
        // Language seeded explicitly: the gender line is emitted only for Russian sessions
        // (AgentPersonaPrompt), so the assertion below must not ride the RU default.
        val prefs = FakeSharedPreferences()
            .seed(AssistantSettings.KEY_AGENT_NAME, "Mira")
            .seed(AssistantSettings.KEY_AGENT_GENDER, "f")
            .seed(AssistantSettings.KEY_AGENT_PERSONA, "engineer")
            .seed(VoiceLanguage.PREF_KEY, VoiceLanguage.RU.code)
        val fixture = RunnerFixture(tools = realTools(FakePorts()), prefs = prefs)

        fixture.llm.enqueueText("Hello.")
        fixture.runner.run(TurnInput.voice("hi"))
        val firstSystem1 = systemAt(fixture, requestIndex = 0, systemIndex = 1)
        assertTrue("name in the sent prompt: $firstSystem1", firstSystem1.contains("Your name is Mira"))
        assertTrue(firstSystem1.contains("unflappable onboard engineer"))
        assertTrue(firstSystem1.contains("feminine gender"))
        val firstConversation = fixture.store.current()?.id

        fixture.llm.enqueueText("Fine.")
        fixture.runner.run(TurnInput.voice("how are you"))
        assertEquals(
            "System[1] stays byte-identical inside one conversation",
            firstSystem1,
            systemAt(fixture, requestIndex = 1, systemIndex = 1),
        )
        assertEquals(firstConversation, fixture.store.current()?.id)

        prefs.seed(AssistantSettings.KEY_AGENT_NAME, "Nova")
        fixture.llm.enqueueText("Hello again.")
        fixture.runner.run(TurnInput.voice("hi again"))

        val rebuiltSystem1 = systemAt(fixture, requestIndex = 2, systemIndex = 1)
        assertTrue(rebuiltSystem1.contains("Your name is Nova"))
        assertFalse(rebuiltSystem1.contains("Mira"))
        assertTrue(firstSystem1.contains("Mira"))
        val rebuilt = fixture.store.current()
        assertNotNull("a conversation is live after the rebuild turn", rebuilt)
        assertNotEquals(
            "a changed signature starts a new conversation",
            firstConversation,
            rebuilt?.id,
        )

        // The gender line is Russian-only: switching the (also model-facing) language drops
        // it from the next conversation's sent System[1] while the name survives.
        prefs.seed(VoiceLanguage.PREF_KEY, VoiceLanguage.EN.code)
        fixture.llm.enqueueText("Hello.")
        fixture.runner.run(TurnInput.voice("hi"))
        val englishSystem1 = systemAt(fixture, requestIndex = 3, systemIndex = 1)
        assertTrue(englishSystem1.contains("Your name is Nova"))
        assertFalse(
            "no feminine-gender line outside Russian sessions: $englishSystem1",
            englishSystem1.contains("feminine gender"),
        )
    }

    @Test
    fun `the sent System0 holds the v3 size budget`() = runTest {
        val fixture = RunnerFixture(tools = realTools(FakePorts()))
        fixture.llm.enqueueText("Done.")
        fixture.runner.run(TurnInput.voice("hi"))

        val system0 = systemAt(fixture, requestIndex = 0, systemIndex = 0)
        val bytes = system0.toByteArray(Charsets.UTF_8).size
        assertTrue(
            "System[0] must stay within the documented 6,144-byte budget (ADR-022), was $bytes bytes",
            bytes <= 6_144,
        )
    }

    @Test
    fun `the sent System0 carries the clock-time and Reply wording the model reads`() = runTest {
        // T2 at the composition level: the wording that reaches the wire is the
        // single native-speech clock rule in the Reply section, not a paraphrase.
        val fixture = RunnerFixture(tools = realTools(FakePorts()))
        fixture.llm.enqueueText("Done.")
        fixture.runner.run(TurnInput.voice("hi"))

        val system0 = systemAt(fixture, requestIndex = 0, systemIndex = 0)
        assertTrue(
            "the Reply section opens the sent prompt: $system0",
            system0.contains("Reply\n- Final reply only; text with a lookup/action call is unspoken (app covers wait)."),
        )
        assertTrue(
            "the clock rule reaches the model verbatim: $system0",
            system0.contains(
                "Say clock times as a native speaker of the reply language would aloud; keep the value; never invent/round.",
            ),
        )
        assertFalse("no competing worded-time rule in the sent prompt", system0.contains("fourteen"))
        assertTrue(
            "the Appendix D day-and-phone section reaches the model: $system0",
            system0.contains("Your day and phone"),
        )
        assertTrue(
            "the Proposals line carries the v2 repeat-the-call boundary: $system0",
            system0.contains(
                "confirm is only for proposals (calendar, reminders, messages); calls and car actions keep \"after yes repeat same call\".",
            ),
        )
    }

    @Test
    fun `a read batch reaches round two complete with the multiple hint and no false skipped`() = runTest {
        val fixture = RunnerFixture(tools = realTools(FakePorts()))
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
            toolCall("place_details", """{"query":"Jumbo"}""")
        }
        fixture.llm.enqueueText("There are three Albert Heijns; Jumbo Centrum is nearby.")
        fixture.runner.run(TurnInput.voice("find a supermarket"))

        val roundTwoTools = toolContentsAt(fixture, requestIndex = 1)
        assertTrue(
            "the multiple hint is visible to the model in the actual prompt, was: $roundTwoTools",
            roundTwoTools.contains("name the differences in one question"),
        )
        assertTrue("the second read result is present", roundTwoTools.contains("Jumbo Centrum"))
        assertFalse(
            "read batches run to completion: no result may claim skipped, was: $roundTwoTools",
            roundTwoTools.contains(""""status":"skipped""""),
        )
    }

    @Test
    fun `call multiple hint reaches the model in the sent prompt and dials nothing`() = runTest {
        val ports = FakePorts()
        val fixture = RunnerFixture(tools = realTools(ports))
        fixture.llm.enqueue { toolCall("call", """{"name":"Jan"}""") }
        fixture.llm.enqueueText("Jan de Vries, Jan Bakker or Jan Smit?")
        fixture.runner.run(TurnInput.voice("call Jan"))

        val roundTwoTools = toolContentsAt(fixture, requestIndex = 1)
        assertTrue(
            "the call multiple hint is visible in the actual prompt, was: $roundTwoTools",
            roundTwoTools.contains("name the differences in one question"),
        )
        assertTrue(roundTwoTools.contains("Jan Bakker"))
        assertTrue("an ambiguous call dials nobody", ports.dialer.dialedNumbers.isEmpty())
    }

    @Test
    fun `earlier today digest excludes conversations ending tainted or unspoken and keeps clean and driver-action endings`() = runTest {
        val fixture = RunnerFixture(tools = realTools(FakePorts()))

        // Conversation A ends with its ONLY exchange tainted by web_search. Idle expiry
        // records the last exchange, so this is discriminating: if Compactor's taint
        // filtering broke, the poisoned exchange would be recorded and rendered below.
        fixture.llm.enqueue { toolCall("web_search", """{"query":"roadworks"}""") }
        fixture.llm.enqueueText("PoisonedClaim roadworks everywhere.")
        fixture.runner.run(TurnInput.voice("search the roadworks"))

        // Conversation B (clean): its first request is the first chance to render A's entry.
        expireIntoNextTurn(fixture, "The cafe terrace is quiet.", "how is the cafe?")
        val afterTainted = systemAt(fixture, requestIndex = 2, systemIndex = 1)
        assertFalse(
            "a conversation ending tainted contributes no digest entry: $afterTainted",
            afterTainted.contains("PoisonedClaim"),
        )
        assertFalse(
            "no earlier-today block is rendered for the tainted conversation: $afterTainted",
            afterTainted.contains("EARLIER TODAY"),
        )
        // Conversation C: a clean turn, then a driver-action exchange appended last (as a
        // failed card tap commits it). Its digest entry must be the driver-action exchange,
        // driver line included — if ACTION_TAG parsing broke, the appended answer would
        // overwrite C's parking answer under C's own driver line instead.
        expireIntoNextTurn(fixture, "Parking is easy here.", "how is parking?")
        val afterClean = systemAt(fixture, requestIndex = fixture.llm.requestCount - 1, systemIndex = 1)
        assertTrue(
            "positive control: B's clean ending is recorded: $afterClean",
            afterClean.contains("cafe terrace is quiet"),
        )
        appendExchange(
            fixture,
            """<driver_action card="k3" button="Navigate" result="failed: navigator_not_installed"/>""",
            "Navigation is unavailable.",
        )

        // Conversation D: the driver-action entry must be rendered with its driver line.
        expireIntoNextTurn(fixture, "Noted.", "ok")
        val afterAction = systemAt(fixture, requestIndex = fixture.llm.requestCount - 1, systemIndex = 1)
        assertTrue(
            "the driver-action driver line survives into the digest: $afterAction",
            afterAction.contains("card button Navigate") &&
                afterAction.contains("failed: navigator_not_installed"),
        )
        assertTrue(
            "the driver-action answer survives into the digest: $afterAction",
            afterAction.contains("Navigation is unavailable"),
        )

        // Conversation D now ends with an unspoken exchange appended last (as a failed
        // round commits spoken=false text). If the spoken filter broke, that text would
        // become the recorded answer; the cafe entry stays as the rendering control.
        appendExchange(
            fixture,
            "<context time=\"x\"/>\n<driver>what is the draft?</driver>",
            "UnspokenDraftSecret",
            spoken = false,
        )
        expireIntoNextTurn(fixture, "Understood.", "ok")
        val afterUnspoken = systemAt(fixture, requestIndex = fixture.llm.requestCount - 1, systemIndex = 1)
        assertFalse(
            "unspoken text never becomes a digest answer: $afterUnspoken",
            afterUnspoken.contains("UnspokenDraftSecret"),
        )
        assertTrue(
            "control: earlier entries still render in the same block: $afterUnspoken",
            afterUnspoken.contains("cafe terrace is quiet"),
        )
    }

    @Test
    fun `set_place here through the engine saves a live fix and refuses a non-live fix`() = runTest {
        val ports = FakePorts()
        val fixture = RunnerFixture(tools = realTools(ports))

        ports.location.fix = GeoFix(lat = 52.374, lon = 4.899, isLive = true)
        fixture.llm.enqueue { toolCall("set_place", """{"name":"Home","here":true}""") }
        fixture.llm.enqueueText("Saved.")
        fixture.runner.run(TurnInput.voice("save this spot as home"))

        assertTrue(
            "the saved result reaches round two, was: ${toolContentsAt(fixture, 1)}",
            toolContentsAt(fixture, 1).contains(""""status":"saved""""),
        )
        val home = ports.memory.slot("home")
        assertEquals(52.374, home?.lat ?: -1.0, 0.0)

        ports.location.fix = GeoFix(lat = 52.374, lon = 4.899, isLive = false)
        fixture.llm.enqueue { toolCall("set_place", """{"name":"Work","here":true}""") }
        fixture.llm.enqueueText("I need a live GPS fix.")
        fixture.runner.run(TurnInput.voice("save this spot as work"))

        assertTrue(
            "the refusal reaches round two, was: ${toolContentsAt(fixture, 3)}",
            toolContentsAt(fixture, 3).contains("no_location"),
        )
        assertEquals("nothing is saved from a non-live fix", null, ports.memory.slot("work"))
    }
}
