package com.bydmate.app.agent.call

import android.provider.ContactsContract.CommonDataKinds.Phone
import com.bydmate.app.agent.AgentFeatureTools
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsAccessDenied
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.agent.contacts.DriverMemoryAliasResolver
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pins the `place_call` contract: number-first resolution across same-name contacts (including
 * the digit-fragment fallback), refusal of numbers nobody owns, ambiguity without a number, the
 * Started/NeedsUserTap/Failed outcome map, and the automation blackout.
 */
class CallToolContributorTest {

    private lateinit var provider: FakeContactsProvider
    private lateinit var starter: FakeCallStarter
    private lateinit var contributor: CallToolContributor

    @Before
    fun setup() {
        provider = FakeContactsProvider()
        starter = FakeCallStarter()
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        contributor = CallToolContributor(provider, DriverMemoryAliasResolver(), resolver)
    }

    private fun phone(number: String): ContactPhone = ContactPhone(
        number = number,
        normalized = ContactNormalizer.normalizeNumber(number),
        type = Phone.TYPE_MOBILE,
    )

    private fun args(contact: String = "", number: String = ""): JSONObject =
        JSONObject().put("contact", contact).put("number", number)

    private fun call(): AgentToolCall = AgentToolCall("1", CallToolContributor.TOOL_PLACE_CALL, "{}")

    private suspend fun place(contact: String = "", number: String = ""): JSONObject =
        JSONObject(contributor.execute(call(), args(contact, number))!!)

    // Two contacts share the display name; the number picks the owner, and the starter receives
    // exactly that second number. The name pick already contains the owner, so the
    // digit-fragment fallback correctly stays idle: a single round-trip.
    @Test fun `number-first round trip dials the second of two same-name numbers`() = runTest {
        provider.contacts = listOf(
            Contact(1L, "Маша", listOf(phone("+79161234561"))),
            Contact(2L, "Маша", listOf(phone("+79161234562"))),
        )

        val result = place(contact = "Маша", number = "89161234562")

        assertTrue(result.getBoolean("ok"))
        assertEquals("calling", result.getString("status"))
        assertEquals("+79161234562", starter.received)
        assertEquals(listOf("Маша"), provider.queries)
    }

    // The name lookup owns nothing diallable here, so the digit-fragment fallback must find the
    // owner on the second lookup — deleting it would refuse a picked label.
    @Test fun `digit-fragment fallback resolves a label the name lookup cannot own`() = runTest {
        provider.contacts = listOf(
            Contact(1L, "Маша", listOf(phone("+79161234561"))),
            Contact(2L, "Иван", listOf(phone("+79161234562"))),
        )

        val result = place(contact = "Маша", number = "+79161234562")

        assertTrue(result.getBoolean("ok"))
        assertEquals("calling", result.getString("status"))
        assertEquals("+79161234562", starter.received)
        assertEquals(listOf("Маша", "+79161234562"), provider.queries)
    }

    @Test fun `a number owned by nobody is refused as not_a_contact`() = runTest {
        provider.contacts = listOf(
            Contact(1L, "Маша", listOf(phone("+79161234561"))),
            Contact(2L, "Маша", listOf(phone("+79161234562"))),
        )

        val result = place(contact = "Маша", number = "+70000000000")

        assertFalse(result.getBoolean("ok"))
        assertEquals("not_a_contact", result.getString("status"))
        assertNull(starter.received)
    }

    @Test fun `name-only with two stored numbers is ambiguous`() = runTest {
        provider.contacts = listOf(
            Contact(3L, "Петя", listOf(phone("+79161234561"), phone("+79161234562"))),
        )

        val result = place(contact = "Петя")

        assertFalse(result.getBoolean("ok"))
        assertEquals("ambiguous", result.getString("status"))
        assertNull(starter.received)
    }

    @Test fun `Started maps to calling`() = runTest {
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))

        val result = place(contact = "Маша")

        assertTrue(result.getBoolean("ok"))
        assertEquals("calling", result.getString("status"))
        assertEquals("+79161234567", starter.received)
    }

    @Test fun `NeedsUserTap maps to dial_opened`() = runTest {
        starter.outcome = CallOutcome.NeedsUserTap("tel:contact")
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))

        val result = place(contact = "Маша")

        assertTrue(result.getBoolean("ok"))
        assertEquals("dial_opened", result.getString("status"))
    }

    @Test fun `Failed maps to call_failed`() = runTest {
        starter.outcome = CallOutcome.Failed("boom")
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))

        val result = place(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("call_failed", result.getString("status"))
    }

    @Test fun `CALL_PHONE denial maps to permission_denied`() = runTest {
        starter.outcome = CallOutcome.Failed(AndroidCallStarter.REASON_PERMISSION_DENIED)
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))

        val result = place(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("permission_denied", result.getString("status"))
    }

    @Test fun `a denied grant degrades to permission_denied without dialling`() = runTest {
        provider.failure = ContactsAccessDenied()
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))

        val result = place(contact = "Маша", number = "+79161234567")

        assertFalse(result.getBoolean("ok"))
        assertEquals("permission_denied", result.getString("status"))
        assertNull(starter.received)
    }

    @Test fun `a provider crash degrades to search_failed without dialling`() = runTest {
        provider.failure = IllegalStateException("cursor gone")
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))

        val result = place(contact = "Маша", number = "+79161234567")

        assertFalse(result.getBoolean("ok"))
        assertEquals("search_failed", result.getString("status"))
        assertNull(starter.received)
    }

    @Test fun `missing contact and number refuses without dialling`() = runTest {
        val result = place()

        assertEquals("missing_contact", result.getString("status"))
        assertNull(starter.received)
    }

    @Test fun `a phoneless contact is an honest no_number`() = runTest {
        provider.contacts = listOf(Contact(9L, "Маша", emptyList()))

        val result = place(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_number", result.getString("status"))
        assertNull(starter.received)
    }

    // A single phone without digits yields no diallable number, so the current code answers with
    // the several-numbers message rather than attempting a dial.
    @Test fun `a single digitless phone is ambiguous rather than dialled`() = runTest {
        provider.contacts = listOf(
            Contact(9L, "Маша", listOf(ContactPhone("—", "", Phone.TYPE_MOBILE))),
        )

        val result = place(contact = "Маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("ambiguous", result.getString("status"))
        assertNull(starter.received)
    }

    @Test fun `schema declares the contact and number contract the tool reads`() {
        val parameters = contributor.schemas().single()
            .getJSONObject("function").getJSONObject("parameters")
        val required = parameters.getJSONArray("required")

        assertTrue(parameters.getJSONObject("properties").has("contact"))
        assertTrue(parameters.getJSONObject("properties").has("number"))
        assertEquals(
            listOf("contact"),
            (0 until required.length()).map { required.getString(it) },
        )
    }

    @Test fun `place_call executes through the schema-declared keys`() = runTest {
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))
        val required = contributor.schemas().single()
            .getJSONObject("function").getJSONObject("parameters").getJSONArray("required")
        val schemaArgs = JSONObject()
        for (i in 0 until required.length()) schemaArgs.put(required.getString(i), "Маша")

        val result = JSONObject(contributor.execute(call(), schemaArgs)!!)

        assertEquals("calling", result.getString("status"))
    }

    @Test fun `schemas agree with supports and execute`() = runTest {
        val names = contributor.schemas().map { it.getJSONObject("function").getString("name") }

        assertEquals(listOf(CallToolContributor.TOOL_PLACE_CALL), names)
        assertTrue(contributor.supports(CallToolContributor.TOOL_PLACE_CALL))
        assertFalse(contributor.supports("no_such_tool"))
        assertNull(contributor.execute(AgentToolCall("1", "no_such_tool", "{}"), args()))
        assertFalse(contributor.offeredInAutomation)
    }

    // A call needs the driver in front of it: automation turns get neither the schema nor the run.
    @Test fun `automation turns neither advertise nor execute place_call`() = runTest {
        val tools = AgentFeatureTools(setOf(contributor))

        assertFalse(tools.advertised(CallToolContributor.TOOL_PLACE_CALL, includeAutomationTools = false))
        assertNull(tools.execute(call(), args(), allowAutomationTools = false))
        assertTrue(tools.advertised(CallToolContributor.TOOL_PLACE_CALL, includeAutomationTools = true))
    }

    private class FakeContactsProvider : ContactsProvider {
        var contacts: List<Contact> = emptyList()
        var failure: Throwable? = null
        val queries = mutableListOf<String>()
        var lastLimit: Int? = null

        override suspend fun search(query: String, limit: Int, includeAddresses: Boolean): Result<List<Contact>> {
            queries += query
            lastLimit = limit
            return failure?.let { Result.failure(it) }
                ?: Result.success(ContactNormalizer.rank(contacts, query).take(limit.coerceAtLeast(1)))
        }
    }

    private class FakeCallStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
        var received: String? = null

        override suspend fun start(normalizedNumber: String): CallOutcome {
            received = normalizedNumber
            return outcome
        }
    }
}
