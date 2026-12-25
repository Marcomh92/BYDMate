package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.ports.ThreadMessageLine
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 `messages` tool contract (plan Sections 4.6.5, 4.6.9): `list` exposes refs and
 * states, `read` ends the turn without repeating the text, `text` is untrusted and taints
 * under `on_request`/`always` but answers `text_disabled` (never `not_allowed`) under
 * `never`, and `dismiss` clears the thread from the unread list.
 */
class MessagesToolTest {

    private val ref: EntityRef = EntityRef.of(EntityKind.THREAD, 1)

    private fun threadEntity(state: String = "not played"): Entity.Thread = Entity.Thread(
        ref = ref,
        level = EntityLevel.DETAIL,
        provenance = Provenance("messages", "messages_inbox", 1L),
        sender = "Anna",
        app = "WhatsApp",
        unreadCount = if (state == "not played") 2 else 0,
        state = state,
        // The entity carries the raw body on purpose: `list` must still never expose it.
        messages = listOf(Entity.Message(sender = "Anna", text = "SENTINEL-ALPHA secret body", atMs = 1_785_000_000_000L)),
    )

    private fun messagesService(
        policy: MessagesAiText,
        readAloudResult: Boolean = true,
    ): Pair<MessagesService, AssistantSettings> {
        val settings = AssistantSettings(FakeSharedPreferences()).also {
            it.setVoiceLanguage(VoiceLanguage.EN)
            it.setMessagesAiText(policy)
        }
        val service = mockk<MessagesService> {
            every { list(any(), any()) } returns listOf(threadEntity())
            // Valid refs only: mockk's any() dummy fails EntityRef's validating constructor.
            every { resolve(ref, any(), any()) } returns threadEntity()
            every { readAloud(ref) } returns readAloudResult
            every { dismiss(ref) } returns true
            // The double only masks when the tool actually forwards maskCodes = true, so a
            // tool that dropped or flipped the argument would leak the raw digits below.
            every { textMessages(ref, any(), any()) } answers {
                val masked = thirdArg<Boolean>()
                val body = if (masked) "SENTINEL-ALPHA a code" else "SENTINEL-ALPHA code 123456"
                listOf(ThreadMessageLine(from = "Anna", atMs = 1_785_000_000_000L, text = body))
            }
        }
        return service to settings
    }

    private fun tool(policy: MessagesAiText, readAloudResult: Boolean = true): MessagesTool {
        val (service, settings) = messagesService(policy, readAloudResult)
        return MessagesTool(service, settings)
    }

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    // L6: the message times the model reads are in the phone's zone, like the chat list's.
    @Test
    fun `L6 text message times use the phone zone`() = runTest {
        val (service, settings) = messagesService(MessagesAiText.ON_REQUEST)
        val phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(
            { 0L },
            java.time.ZoneId.of("Asia/Kathmandu"),
        )
        val messagesTool = MessagesTool(service, settings, phoneTime)

        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"text","ref":"t1"}"""),
            ScopeFixture().context(),
        )

        // 1_785_000_000_000 ms is 17:20 UTC, which is 23:05 in Kathmandu (+05:45).
        assertEquals("23:05", json(result).getJSONArray("messages").getJSONObject(0).getString("at"))
    }

    @Test
    fun `list returns the thread refs and states without message text`() = runTest {
        val messagesTool = tool(MessagesAiText.ON_REQUEST)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"list"}"""),
            ScopeFixture().context(),
        )

        assertTrue(result.ok)
        assertEquals("messages", result.status)
        val chats = json(result).getJSONArray("chats")
        assertEquals(1, chats.length())
        // The entity seeding this list does carry a message body, so these assertions can
        // actually fail if the summary ever grows a text/messages field.
        assertFalse("list must never carry message text", result.json.contains("SENTINEL"))
        val chatKeys = mutableSetOf<String>()
        chats.getJSONObject(0).keys().forEachRemaining { chatKeys += it }
        assertEquals("list exposes exactly the summary fields", setOf("ref", "from", "app", "new", "state"), chatKeys)
        assertFalse("list is not tainted output", json(result).optBoolean("untrusted", false))
    }

    @Test
    fun `read ends the turn and tells the model not to repeat the text`() = runTest {
        val messagesTool = tool(MessagesAiText.ON_REQUEST)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"read","ref":"t1"}"""),
            ScopeFixture().context(),
        )

        assertTrue(result.ok)
        assertEquals("read_aloud", result.status)
        assertTrue("read must end the turn: the app speaks", result.endsTurn)
        assertTrue(result.hint.orEmpty().contains("don't repeat it"))
    }

    @Test
    fun `read that cannot be spoken fails without claiming the text`() = runTest {
        val messagesTool = tool(MessagesAiText.ON_REQUEST, readAloudResult = false)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"read","ref":"t1"}"""),
            ScopeFixture().context(),
        )

        assertFalse(result.ok)
        assertEquals("failed", result.status)
        assertFalse(result.endsTurn)
    }

    @Test
    fun `text under on request returns untrusted masked text`() = runTest {
        val (service, settings) = messagesService(MessagesAiText.ON_REQUEST)
        val messagesTool = MessagesTool(service, settings)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"text","ref":"t1"}"""),
            ScopeFixture().context(),
        )

        assertTrue(result.ok)
        assertEquals("text", result.status)
        assertTrue("text results are untrusted and taint the turn", result.untrusted)
        assertTrue(json(result).getBoolean("untrusted"))
        assertTrue(result.json.contains("SENTINEL-ALPHA"))
        assertFalse("the masked code digits must not reach the model", result.json.contains("123456"))
        verify(exactly = 1) { service.textMessages(ref, VoiceLanguage.EN, true) }
    }

    @Test
    fun `text under always returns the same masked text because the driver opted in`() = runTest {
        // Distinguishing assertion: the policy itself differs (the tool reads it from
        // settings), while the masking contract of the text action stays identical.
        val (service, settings) = messagesService(MessagesAiText.ALWAYS)
        assertEquals(MessagesAiText.ALWAYS, settings.messagesAiText())
        val messagesTool = MessagesTool(service, settings)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"text","ref":"t1"}"""),
            ScopeFixture().context(),
        )

        assertEquals("text", result.status)
        assertTrue(result.json.contains("SENTINEL-ALPHA"))
        assertFalse("codes stay masked under always too", result.json.contains("123456"))
        verify(exactly = 1) { service.textMessages(ref, VoiceLanguage.EN, true) }
    }

    @Test
    fun `text under never answers text_disabled and never carries the text`() = runTest {
        val (service, settings) = messagesService(MessagesAiText.NEVER)
        val messagesTool = MessagesTool(service, settings)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"text","ref":"t1"}"""),
            ScopeFixture().context(),
        )

        assertFalse(result.ok)
        assertEquals("text_disabled", result.status)
        assertFalse("never must not be confused with the framework status", result.json.contains("not_allowed"))
        assertFalse("no message text may be returned under never", result.json.contains("SENTINEL"))
        assertFalse(result.untrusted)
        verify(exactly = 0) { service.textMessages(ref, any(), any()) }
    }

    @Test
    fun `dismiss clears the thread and reports dismissed`() = runTest {
        val messagesTool = tool(MessagesAiText.ON_REQUEST)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"dismiss","ref":"t1"}"""),
            ScopeFixture().context(),
        )

        assertTrue(result.ok)
        assertEquals("dismissed", result.status)
    }

    @Test
    fun `unknown thread ref is not found`() = runTest {
        val (service, settings) = messagesService(MessagesAiText.ON_REQUEST)
        every { service.resolve(EntityRef.of(EntityKind.THREAD, 9), any(), any()) } returns null
        val messagesTool = MessagesTool(service, settings)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"dismiss","ref":"t9"}"""),
            ScopeFixture().context(),
        )

        assertFalse(result.ok)
        assertEquals("not_found", result.status)
    }

    @Test
    fun `a contact ref where a thread ref belongs is invalid args`() = runTest {
        val messagesTool = tool(MessagesAiText.ON_REQUEST)
        val result = messagesTool.execute(
            validatedArgs(messagesTool, """{"action":"text","ref":"c1"}"""),
            ScopeFixture().context(),
        )

        assertEquals("invalid_args", result.status)
    }

    @Test
    fun `per action policies keep reads cheap and taint only text`() {
        val messagesTool = tool(MessagesAiText.ON_REQUEST)
        val listPolicy = messagesTool.policyFor(validatedArgs(messagesTool, """{"action":"list"}"""))
        val textPolicy = messagesTool.policyFor(validatedArgs(messagesTool, """{"action":"text","ref":"t1"}"""))
        val readPolicy = messagesTool.policyFor(validatedArgs(messagesTool, """{"action":"read","ref":"t1"}"""))

        assertEquals(ToolRisk.READ, listPolicy.risk)
        assertEquals(ToolConcurrency.READ_ONLY, listPolicy.concurrency)
        assertEquals(6_000L, listPolicy.timeoutMs)
        assertFalse(listPolicy.untrustedOutput)

        assertEquals(ToolRisk.READ, textPolicy.risk)
        assertTrue("text output must taint the turn at the policy level", textPolicy.untrustedOutput)

        assertEquals(ToolRisk.ACT, readPolicy.risk)
        assertEquals(ToolConcurrency.EXCLUSIVE, readPolicy.concurrency)
        assertEquals(10_000L, readPolicy.timeoutMs)
        assertEquals(ToolAutomation.DENIED, readPolicy.automation)
    }

    @Test
    fun `availability follows the persisted messages capability`() = runTest {
        val messagesTool = tool(MessagesAiText.ON_REQUEST)

        assertTrue(
            messagesTool.available(
                AvailabilityContext(
                    origin = com.bydmate.app.assistant.tools.ToolOrigin.VOICE,
                    capabilities = CapabilityAvailability(messages = true),
                ),
            ),
        )
        assertFalse(
            messagesTool.available(
                AvailabilityContext(
                    origin = com.bydmate.app.assistant.tools.ToolOrigin.VOICE,
                    capabilities = CapabilityAvailability(messages = false),
                ),
            ),
        )
    }
}
