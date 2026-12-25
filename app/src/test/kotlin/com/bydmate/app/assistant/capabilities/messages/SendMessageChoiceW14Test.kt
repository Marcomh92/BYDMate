package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.ReplyTarget
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneContactNumber
import com.bydmate.app.phonelink.PhoneNumberKind
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Named readiness cases MSG-05 and MSG-20 from plan W-14: for a contact with two mobile
 * numbers, the `choose_number` answer can be passed back to `send_message` (by option index
 * or last digits, never by full number) and reaches `needs_confirmation` for the chosen
 * number; and a chat that can no longer be replied to offers a new message or an SMS instead
 * of a dead end.
 *
 * Logic verified: real [SendMessageTool] over recording link doubles and a [ScopeFixture] gate.
 */
class SendMessageChoiceW14Test {

    private class Harness(
        replyTarget: ReplyTarget? = null,
        secondNumber: String = "0687654321",
    ) {
        val settings: AssistantSettings = AssistantSettings(FakeSharedPreferences())
        val fixture = ScopeFixture()
        val tool: SendMessageTool

        init {
            settings.setMessagesSmsFallback(true)
            val contacts = listOf(
                PhoneContact(
                    contactId = "p1",
                    name = "Anna de Vries",
                    numbers = listOf(
                        PhoneContactNumber("0612345678", PhoneNumberKind.MOBILE, primary = true, e164 = "+31612345678"),
                        PhoneContactNumber(secondNumber, PhoneNumberKind.MOBILE, primary = false, e164 = "+31${secondNumber.drop(1)}"),
                    ),
                ),
            )
            val linkContacts = mockk<LinkContactsSource> {
                coEvery { lookupByName(any(), any()) } returns LinkResult.Ok(contacts)
                every { rememberedContact(any()) } returns null
            }
            val linkMessages = mockk<LinkMessagesSource> {
                coEvery { routes(any(), any()) } returns LinkResult.Ok(emptyList())
            }
            val messages = mockk<MessagesService> {
                every { replyTarget(EntityRef.of(EntityKind.THREAD, 1)) } returns replyTarget
                every { replyTarget(EntityRef.of(EntityKind.THREAD, 2)) } returns replyTarget
            }
            tool = SendMessageTool(messages, linkMessages, linkContacts, settings)
        }

        fun proposalArgs(result: com.bydmate.app.assistant.tools.ToolResult): JSONObject {
            val ref = JSONObject(result.json).getString("proposal")
            val args = fixture.gate.registry.byRef(ref)?.normalizedArguments
            assertTrue("proposal $ref must be registered", args != null)
            return JSONObject(args.orEmpty())
        }
    }

    private suspend fun Harness.chooseByIndex(): Pair<String, com.bydmate.app.assistant.tools.ToolResult> {
        val first = tool.execute(
            validatedArgs(tool, """{"to":"Anna de Vries","text":"Hi Anna"}"""),
            fixture.context(),
        )
        assertEquals("choose_number", first.status)
        assertFalse("no full number may reach the model: ${first.json}", first.json.contains("0612345678"))
        assertFalse(first.json.contains("0687654321"))
        assertFalse(first.json.contains("+31612345678"))
        assertFalse(first.json.contains("+31687654321"))
        val contactRef = JSONObject(first.json).getString("ref")
        assertTrue(contactRef.startsWith("c"))

        val second = tool.execute(
            validatedArgs(tool, """{"to":"$contactRef","text":"Hi Anna","number":"2","app":"sms"}"""),
            fixture.context(),
        )
        return contactRef to second
    }

    // MSG-05: the answer to choose_number goes back as the option index and lands on
    // needs_confirmation for the second mobile, without the model ever seeing a full number.
    @Test
    fun `MSG-05 choose number by index passes back to a confirmation for the second mobile`() = runTest {
        val h = Harness()
        val (_, second) = h.chooseByIndex()

        assertEquals("needs_confirmation", second.status)
        assertFalse("the model result must carry no full number: ${second.json}", second.json.contains("0612345678"))
        assertFalse(second.json.contains("0687654321"))
        assertFalse(second.json.contains("+31687654321"))

        val args = h.proposalArgs(second)
        assertEquals("sms", args.getString("route"))
        assertTrue(
            "the chosen number is the second mobile: $args",
            args.getString("number").contains("87654321"),
        )
    }

    // MSG-05: the same pass-back by last digits (the other model-safe selector) picks the
    // same second mobile.
    @Test
    fun `MSG-05 choose number by last digits passes back to the same confirmation`() = runTest {
        val h = Harness()
        val first = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Hi Anna"}"""),
            h.fixture.context(),
        )
        assertEquals("choose_number", first.status)
        val contactRef = JSONObject(first.json).getString("ref")

        val second = h.tool.execute(
            validatedArgs(h.tool, """{"to":"$contactRef","text":"Hi Anna","number":"4321","app":"sms"}"""),
            h.fixture.context(),
        )

        assertEquals("needs_confirmation", second.status)
        assertTrue(h.proposalArgs(second).getString("number").contains("87654321"))
    }

    // L11: last digits "0001" are a number selector, not option index 1.
    @Test
    fun `L11 last digits with leading zeros pick the number that ends in them`() = runTest {
        val h = Harness(secondNumber = "0687650001")
        val first = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Hi Anna"}"""),
            h.fixture.context(),
        )
        val contactRef = JSONObject(first.json).getString("ref")

        val second = h.tool.execute(
            validatedArgs(h.tool, """{"to":"$contactRef","text":"Hi Anna","number":"0001","app":"sms"}"""),
            h.fixture.context(),
        )

        assertEquals("needs_confirmation", second.status)
        val number = h.proposalArgs(second).getString("number")
        assertTrue("the second mobile, not option 1: $number", number.endsWith("87650001"))
    }

    // MSG-20: a chat that cannot be replied to any more answers no_route with a hint that
    // offers a new message or a text message (SMS) instead.
    @Test
    fun `MSG-20 unrepliable chat offers a new message or SMS`() = runTest {
        val target = ReplyTarget(
            ref = EntityRef.of(EntityKind.THREAD, 1),
            threadId = "th1",
            sender = "Anna",
            app = "whatsapp",
            appLabel = "WhatsApp",
            group = false,
            groupTitle = null,
            canReply = false,
        )
        val h = Harness(replyTarget = target)
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"reply_to":"t1","text":"Hi"}"""),
            h.fixture.context(),
        )

        assertFalse(result.ok)
        assertEquals("no_route", result.status)
        val hint = result.hint.orEmpty()
        assertTrue("hint must offer a new message: $hint", hint.contains("new message"))
        assertTrue("hint must offer an SMS: $hint", hint.contains("SMS"))
    }
}
