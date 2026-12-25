package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.ports.ReplyTarget
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneContactNumber
import com.bydmate.app.phonelink.PhoneNumberKind
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.phonelink.PhoneRouteMatch
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 `send_message` routing and proposals (plan Sections 4.6.6-4.6.8): the named app
 * wins, then the phone's one-to-one route (saved reply link included), then SMS to the
 * single mobile number, then `no_route`. Ambiguity answers `multiple` (contact refs) and
 * `choose_number` (masked options, never raw numbers). The raw SMS number lives only in
 * the proposal's normalized arguments, never in the model-facing result.
 */
class SendMessageToolTest {

    private val routeCalls: MutableList<Pair<String?, List<String>?>> = Collections.synchronizedList(mutableListOf())

    private fun phoneContact(
        id: String = "p1",
        name: String = "Anna de Vries",
        numbers: List<PhoneContactNumber> = listOf(
            PhoneContactNumber("0612345678", PhoneNumberKind.MOBILE, primary = true, e164 = "+31612345678"),
        ),
    ): PhoneContact = PhoneContact(contactId = id, name = name, numbers = numbers)

    private fun route(
        threadId: String = "route-th1",
        appLabel: String = "WhatsApp",
        kind: PhoneRouteKind = PhoneRouteKind.SAVED,
        ageMin: Int = 95,
    ): PhoneRoute = PhoneRoute(
        threadId = threadId,
        app = appLabel.lowercase(),
        appLabel = appLabel,
        kind = kind,
        match = PhoneRouteMatch.NUMBER,
        ageMin = ageMin,
    )

    private class Harness(
        contacts: List<PhoneContact>,
        routes: List<PhoneRoute>,
        routeCalls: MutableList<Pair<String?, List<String>?>>,
        replyTarget: ReplyTarget?,
        smsFallback: Boolean = true,
    ) {
        val settings: AssistantSettings = AssistantSettings(FakeSharedPreferences())
        val fixture = ScopeFixture()
        val tool: SendMessageTool

        init {
            settings.setMessagesSmsFallback(smsFallback)
            val linkContacts = mockk<LinkContactsSource> {
                coEvery { lookupByName(any(), any()) } returns LinkResult.Ok(contacts)
                every { rememberedContact(any()) } returns null
            }
            val linkMessages = mockk<LinkMessagesSource> {
                coEvery { routes(any(), any()) } answers {
                    routeCalls += firstArg<String?>() to secondArg<List<String>?>()
                    LinkResult.Ok(routes)
                }
            }
            val messages = mockk<MessagesService> {
                // Valid refs only: mockk's any() dummy fails EntityRef's validating constructor.
                // The reply tests pass t1 and t2 (see the reply_to arguments below).
                every { replyTarget(EntityRef.of(EntityKind.THREAD, 1)) } returns replyTarget
                every { replyTarget(EntityRef.of(EntityKind.THREAD, 2)) } returns replyTarget
            }
            tool = SendMessageTool(messages, linkMessages, linkContacts, settings)
        }

        fun seedContact(
            name: String = "Anna de Vries",
            numbers: List<Entity.ContactNumber> = listOf(Entity.ContactNumber("mobile", "0612345678")),
        ): EntityRef {
            val ref = fixture.entities.allocate(EntityKind.CONTACT)
            fixture.entities.put(
                Entity.Contact(
                    ref = ref,
                    level = EntityLevel.DETAIL,
                    provenance = Provenance("contacts", "device_contacts", 1L),
                    name = name,
                    numbers = numbers,
                ),
            )
            return ref
        }

        fun proposalArgs(result: com.bydmate.app.assistant.tools.ToolResult): JSONObject {
            val ref = JSONObject(result.json).getString("proposal")
            val args = fixture.gate.registry.byRef(ref)?.normalizedArguments
            assertTrue("proposal $ref must be registered", args != null)
            return JSONObject(args.orEmpty())
        }
    }

    private fun harness(
        contacts: List<PhoneContact> = listOf(phoneContact()),
        routes: List<PhoneRoute> = listOf(route()),
        replyTarget: ReplyTarget? = null,
        smsFallback: Boolean = true,
    ): Harness {
        routeCalls.clear()
        return Harness(contacts, routes, routeCalls, replyTarget, smsFallback)
    }

    @Test
    fun `saved link route stages a proposal naming the route and its age`() = runTest {
        val h = harness()
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Running late"}"""),
            h.fixture.context(),
        )

        assertTrue(result.ok)
        assertEquals("needs_confirmation", result.status)
        val body = JSONObject(result.json)
        assertEquals("x1", body.getString("proposal"))
        assertEquals("whatsapp_saved_link", body.getString("route"))
        assertEquals("Message to Anna de Vries via WhatsApp", body.getString("summary"))
        assertTrue(result.hint.orEmpty().contains("Send it to Anna de Vries on WhatsApp?"))

        val args = h.proposalArgs(result)
        assertEquals("new", args.getString("kind"))
        assertEquals("whatsapp_saved_link", args.getString("route"))
        assertEquals("route-th1", args.getString("thread_id"))
        assertEquals(95, args.getInt("age_min"))
        assertEquals("Running late", args.getString("text"))
    }

    @Test
    fun `the app the driver named wins over a newer route on another app`() = runTest {
        val h = harness(
            routes = listOf(
                route(threadId = "signal-th", appLabel = "Signal", kind = PhoneRouteKind.ACTIVE, ageMin = 2),
                route(threadId = "wa-th", appLabel = "WhatsApp", kind = PhoneRouteKind.SAVED, ageMin = 90),
            ),
        )
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Hi","app":"whatsapp"}"""),
            h.fixture.context(),
        )

        assertEquals("needs_confirmation", result.status)
        assertEquals("whatsapp_saved_link", JSONObject(result.json).getString("route"))
        assertEquals("wa-th", h.proposalArgs(result).getString("thread_id"))
    }

    @Test
    fun `without a chat route the sms fallback proposes a text message to the one mobile`() = runTest {
        val h = harness(routes = emptyList())
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Running late"}"""),
            h.fixture.context(),
        )

        assertEquals("needs_confirmation", result.status)
        val body = JSONObject(result.json)
        assertEquals("sms", body.getString("route"))
        assertTrue(result.hint.orEmpty().contains("as a text message"))
        assertFalse("the raw number must never reach the model: ${result.json}", result.json.contains("0612345678"))

        val args = h.proposalArgs(result)
        assertEquals("sms", args.getString("route"))
        // ContactNormalizer keys a Dutch national `06...` number as `+316...` by design,
        // and the SMS proposal carries that normalized/e164 form.
        assertEquals("+31612345678", args.getString("number"))
    }

    @Test
    fun `an explicit sms app skips the route lookup entirely`() = runTest {
        val h = harness(routes = listOf(route()))
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Hi","app":"sms"}"""),
            h.fixture.context(),
        )

        assertEquals("sms", JSONObject(result.json).getString("route"))
        assertTrue("messages.routes must not be consulted for an explicit sms: $routeCalls", routeCalls.isEmpty())
    }

    @Test
    fun `no route and sms fallback off answers no_route`() = runTest {
        val h = harness(routes = emptyList(), smsFallback = false)
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Hi"}"""),
            h.fixture.context(),
        )

        assertFalse(result.ok)
        assertEquals("no_route", result.status)
        assertTrue(result.hint.orEmpty().contains("SMS fallback is off"))
    }

    @Test
    fun `several people with the name answer multiple with contact refs`() = runTest {
        val h = harness(
            contacts = listOf(
                phoneContact(id = "p1", name = "Anna de Vries"),
                phoneContact(
                    id = "p2",
                    name = "Anna Bakker",
                    numbers = listOf(
                        PhoneContactNumber("+31687654321", PhoneNumberKind.MOBILE, primary = true, e164 = "+31687654321"),
                    ),
                ),
            ),
        )
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna","text":"Hi"}"""),
            h.fixture.context(),
        )

        assertTrue(result.ok)
        assertEquals("multiple", result.status)
        val matches = JSONObject(result.json).getJSONArray("matches")
        assertEquals(2, matches.length())
        val names = (0 until matches.length()).map { matches.getJSONObject(it).getString("name") }
        assertEquals(listOf("Anna de Vries", "Anna Bakker"), names)
        val refs = (0 until matches.length()).map { matches.getJSONObject(it).getString("ref") }
        assertTrue("refs are contact refs: $refs", refs.all { it.startsWith("c") })
        assertFalse(result.json.contains("+31612345678"))
        assertFalse(result.json.contains("+31687654321"))
    }

    @Test
    fun `several mobile numbers answer choose_number with masked options only`() = runTest {
        val h = harness(
            contacts = listOf(
                phoneContact(
                    numbers = listOf(
                        PhoneContactNumber("0612345678", PhoneNumberKind.MOBILE, primary = true, e164 = "+31612345678"),
                        PhoneContactNumber("0687654321", PhoneNumberKind.MOBILE, primary = false, e164 = "+31687654321"),
                    ),
                ),
            ),
            routes = emptyList(),
        )
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Hi"}"""),
            h.fixture.context(),
        )

        assertEquals("choose_number", result.status)
        assertFalse("full numbers must never reach the model: ${result.json}", result.json.contains("0612345678"))
        assertFalse(result.json.contains("0687654321"))
        assertFalse(result.json.contains("+31612345678"))
    }

    @Test
    fun `a local contact and the same phone contact dedupe into one sms proposal`() = runTest {
        val h = harness(routes = emptyList())
        h.seedContact()
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"to":"Anna de Vries","text":"Hi"}"""),
            h.fixture.context(),
        )

        // The local entity holds 0612345678 and the phone contact the same subscriber
        // as +31612345678. Without the e164/last-9 merge the name would resolve to two
        // people (multiple) or two SMS numbers (choose_number) instead of one proposal.
        assertEquals("needs_confirmation", result.status)
        assertEquals("sms", JSONObject(result.json).getString("route"))
    }

    @Test
    fun `reply to a person names the sender and the app`() = runTest {
        val target = ReplyTarget(
            ref = EntityRef.of(EntityKind.THREAD, 1),
            threadId = "th1",
            sender = "Anna",
            app = "whatsapp",
            appLabel = "WhatsApp",
            group = false,
            groupTitle = null,
            canReply = true,
        )
        val h = harness(replyTarget = target)
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"reply_to":"t1","text":"On my way"}"""),
            h.fixture.context(),
        )

        assertEquals("needs_confirmation", result.status)
        val body = JSONObject(result.json)
        assertEquals("Reply to Anna via WhatsApp", body.getString("summary"))
        assertTrue(result.hint.orEmpty().contains("Send it to Anna?"))
        val args = h.proposalArgs(result)
        assertEquals("reply", args.getString("kind"))
        assertEquals("th1", args.getString("thread_id"))
    }

    @Test
    fun `reply to a group names the group in the summary and the question`() = runTest {
        val target = ReplyTarget(
            ref = EntityRef.of(EntityKind.THREAD, 2),
            threadId = "th9",
            sender = "Family",
            app = "whatsapp",
            appLabel = "WhatsApp",
            group = true,
            groupTitle = "Family",
            canReply = true,
        )
        val h = harness(replyTarget = target)
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"reply_to":"t2","text":"See you Sunday"}"""),
            h.fixture.context(),
        )

        val body = JSONObject(result.json)
        assertEquals("Reply to the group Family via WhatsApp", body.getString("summary"))
        assertTrue(result.hint.orEmpty().contains("Send it to the group Family?"))
        assertEquals("Family", h.proposalArgs(result).getString("group"))
    }

    @Test
    fun `read back on makes the hint read the text back before asking`() = runTest {
        val target = ReplyTarget(EntityRef.of(EntityKind.THREAD, 1), "th1", "Anna", "whatsapp", "WhatsApp", false, null, true)
        val h = harness(replyTarget = target)
        h.settings.setMessagesReadBack(true)
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"reply_to":"t1","text":"On my way"}"""),
            h.fixture.context(),
        )

        assertTrue(result.hint.orEmpty(), result.hint.orEmpty().contains("Read the message back, then ask"))
    }

    @Test
    fun `a thread without a reply action answers no_route`() = runTest {
        val target = ReplyTarget(EntityRef.of(EntityKind.THREAD, 1), "th1", "Anna", "whatsapp", "WhatsApp", false, null, false)
        val h = harness(replyTarget = target)
        val result = h.tool.execute(
            validatedArgs(h.tool, """{"reply_to":"t1","text":"Hi"}"""),
            h.fixture.context(),
        )

        assertFalse(result.ok)
        assertEquals("no_route", result.status)
    }
}
