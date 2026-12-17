package com.bydmate.app.agent.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import com.bydmate.app.agent.AgentFeatureTools
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pins the contacts pack contract: single match returns the number, several matches present a
 * `"contact"` pick whose labels carry the number, `navigate_to_contact` returns the stored
 * address or an honest failure, and several addressed matches present `"contact_place"` labels
 * the model can pass straight to `navigation_start`. Also pins the query/limit plumbing, the
 * failure map, the pick option caps, and the automation blackout. Names, numbers, and addresses
 * are returned in full — no length clipping.
 */
class ContactsToolContributorTest {

    private lateinit var provider: FakeContactsProvider
    private lateinit var presenter: FakeChoicePresenter
    private lateinit var sessions: ChoiceSessionManager
    private lateinit var contributor: ContactsToolContributor

    @Before
    fun setup() {
        provider = FakeContactsProvider()
        presenter = FakeChoicePresenter()
        val clock = ChoiceClock { 0L }
        sessions = ChoiceSessionManager(presenter, clock, ChoiceSelectionBridge(clock))
        contributor = ContactsToolContributor(provider, DriverMemoryAliasResolver(), sessions)
    }

    private fun phone(number: String, type: Int = Phone.TYPE_MOBILE): ContactPhone = ContactPhone(
        number = number,
        normalized = ContactNormalizer.normalizeNumber(number),
        type = type,
    )

    private fun contact(
        id: Long,
        name: String,
        vararg numbers: String,
        address: String? = null,
    ): Contact = Contact(id, name, numbers.map { phone(it) }, address)

    private fun call(name: String): AgentToolCall = AgentToolCall("1", name, "{}")

    private fun args(query: String): JSONObject = JSONObject().put("query", query)

    private suspend fun search(query: String): JSONObject =
        JSONObject(contributor.execute(call(ContactsToolContributor.TOOL_SEARCH), args(query))!!)

    private suspend fun navigate(query: String): JSONObject =
        JSONObject(contributor.execute(call(ContactsToolContributor.TOOL_NAVIGATE), args(query))!!)

    @Test fun `search with a single match returns the number directly`() = runTest {
        provider.contacts = listOf(contact(1L, "Маша", "+79161234567"))

        val result = search("маша")

        assertTrue(result.getBoolean("ok"))
        assertEquals("found", result.getString("status"))
        assertEquals("+79161234567", result.getString("number"))
        assertEquals(listOf("маша"), provider.queries)
        assertEquals(8, provider.lastLimit)
        // Address lookup costs one extra provider query per contact: a name search never pays it.
        assertEquals(false, provider.lastIncludeAddresses)
    }

    @Test fun `search with several matches presents a contact pick carrying the numbers`() = runTest {
        presenter.showResult = true
        provider.contacts = listOf(
            contact(1L, "Маша Иванова", "+79161234561"),
            contact(2L, "Маша Петрова", "+79161234562"),
        )

        val result = search("маша")
        val options = result.getJSONArray("options")

        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals("shown", result.getString("surface"))
        assertEquals("List the options and ask which to choose", result.getString("hint"))
        assertEquals(2, options.length())
        assertTrue(options.getString(0).endsWith("+79161234561"))
        assertTrue(options.getString(1).endsWith("+79161234562"))
        assertEquals(ContactsToolContributor.CHOICE_KIND, sessions.current()?.kind)
    }

    @Test fun `contact pick carries the phone type line`() = runTest {
        provider.contacts = listOf(
            Contact(1L, "Маша Иванова", listOf(phone("+79161234561", Phone.TYPE_MOBILE))),
            Contact(2L, "Петя Иванов", listOf(phone("+79161234562", Phone.TYPE_HOME))),
        )

        search("иванов")

        assertEquals(
            listOf("мобильный", "домашний"),
            sessions.current()?.options?.map { it.detail },
        )
    }

    @Test fun `search with no match is an honest not_found`() = runTest {
        provider.contacts = listOf(contact(1L, "Маша", "+79161234567"))

        val result = search("никого")

        assertFalse(result.getBoolean("ok"))
        assertEquals("not_found", result.getString("status"))
    }

    @Test fun `search with a blank query refuses without touching the provider`() = runTest {
        val result = search("   ")

        assertEquals("missing_query", result.getString("status"))
        assertTrue(provider.queries.isEmpty())
    }

    @Test fun `search maps a denied grant to permission_denied`() = runTest {
        provider.failure = ContactsAccessDenied()

        val result = search("маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("permission_denied", result.getString("status"))
    }

    @Test fun `search maps a provider crash to search_failed`() = runTest {
        provider.failure = IllegalStateException("cursor gone")

        val result = search("маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("search_failed", result.getString("status"))
    }

    @Test fun `navigate with a single addressed match returns the destination`() = runTest {
        provider.contacts = listOf(
            contact(1L, "Маша", "+79161234567", address = "Москва, ул. Ленина, 12"),
        )

        val result = navigate("маша")

        assertTrue(result.getBoolean("ok"))
        assertEquals("Москва, ул. Ленина, 12", result.getString("destination"))
        assertEquals(true, provider.lastIncludeAddresses)
    }

    @Test fun `navigate without any address is an honest no_address`() = runTest {
        provider.contacts = listOf(contact(1L, "Маша", "+79161234567"))

        val result = navigate("маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_address", result.getString("status"))
    }

    // `navigation_start` rejects only a blank destination (NavigationToolContributor.start), so a
    // non-blank label carrying the full address is directly usable as its destination argument.
    @Test fun `navigate with two matches presents place labels usable as navigation destinations`() = runTest {
        presenter.showResult = true
        provider.contacts = listOf(
            contact(1L, "Маша Иванова", "+79161234561", address = "Москва, ул. Ленина, 12"),
            contact(2L, "Маша Петрова", "+79161234562", address = "Москва, ул. Пушкина, 1"),
        )

        val result = navigate("маша")
        val options = result.getJSONArray("options")

        assertEquals(ContactsToolContributor.CHOICE_PLACE_KIND, sessions.current()?.kind)
        assertEquals("shown", result.getString("surface"))
        assertEquals(2, options.length())
        for (i in 0 until options.length()) {
            assertTrue("blank label unusable as a destination", options.getString(i).isNotBlank())
        }
        assertEquals(
            "Маша Иванова, Москва, ул. Ленина, 12",
            options.getString(0),
        )
        assertEquals(
            "Маша Петрова, Москва, ул. Пушкина, 1",
            options.getString(1),
        )
    }

    @Test fun `navigate with one addressed match among two presents a single-option pick`() = runTest {
        presenter.showResult = true
        provider.contacts = listOf(
            contact(1L, "Маша Иванова", "+79161234561", address = "Москва, ул. Ленина, 12"),
            contact(2L, "Маша Петрова", "+79161234562"),
        )

        val result = navigate("маша")
        val options = result.getJSONArray("options")

        assertEquals(ContactsToolContributor.CHOICE_PLACE_KIND, sessions.current()?.kind)
        assertEquals(1, options.length())
        assertTrue(options.getString(0).endsWith("Москва, ул. Ленина, 12"))
    }

    // Labels are built strictly above the removed 64-char place-label cap, so a restored clip
    // would change them and fail here. (The four-option count cap has its own test below.)
    @Test fun `navigate with four long address labels preserves them in full`() = runTest {
        presenter.showResult = true
        val name = "Н".repeat(60)
        val address = "ул. Ленина, 12, кв. 34, подъезд 7"
        provider.contacts = (1L..4L).map { id ->
            contact(id, name, "+7916123456$id", address = address)
        }

        val result = navigate("н")
        val options = result.getJSONArray("options")

        assertEquals(4, options.length())
        for (i in 0 until options.length()) {
            assertEquals("$name, $address", options.getString(i))
        }
    }

    @Test fun `navigate with more than four addressed matches shows four with the overflow hint`() = runTest {
        presenter.showResult = true
        provider.contacts = (1L..6L).map { id ->
            contact(id, "Маша $id", "+7916123456$id", address = "Москва, ул. Ленина, $id")
        }

        val result = navigate("маша")
        val options = result.getJSONArray("options")

        assertEquals(ContactsToolContributor.CHOICE_PLACE_KIND, sessions.current()?.kind)
        assertEquals(4, options.length())
        assertEquals("Showing the first ones — clarify if it is not the right one", result.getString("hint"))
        for (i in 0 until options.length()) {
            assertEquals("Маша ${i + 1}, Москва, ул. Ленина, ${i + 1}", options.getString(i))
        }
    }

    @Test fun `search with a single long-named match returns the full name and number`() = runTest {
        val name = "Маша " + "И".repeat(100)
        val number = "+7" + "916".repeat(15)
        provider.contacts = listOf(contact(1L, name, number))

        val result = search("маша")

        assertEquals(name, result.getString("contact"))
        assertEquals(number, result.getString("number"))
    }

    @Test fun `navigate with a single match returns the full long address`() = runTest {
        val address = "Москва, " + "ул. Ленина, 12, ".repeat(10)
        provider.contacts = listOf(
            contact(1L, "Маша", "+79161234567", address = address),
        )

        val result = navigate("маша")

        assertEquals(address, result.getString("destination"))
    }

    @Test fun `more matches than shown use the overflow hint`() = runTest {
        provider.contacts = listOf(
            contact(1L, "Маша Иванова", "+79161234561"),
            contact(2L, "Маша Петрова", "+79161234562"),
        )
        val fewHint = search("маша").getString("hint")
        provider.contacts = (1L..6L).map { id -> contact(id, "Маша $id", "+7916123456$id") }

        val many = search("маша")

        assertEquals(5, many.getJSONArray("options").length())
        assertTrue("overflow must switch the hint", many.getString("hint") != fewHint)
    }

    @Test fun `a pick nobody can see reports spoken_only with the options`() = runTest {
        presenter.showResult = false
        provider.contacts = listOf(
            contact(1L, "Маша Иванова", "+79161234561"),
            contact(2L, "Маша Петрова", "+79161234562"),
        )

        val result = search("маша")

        assertEquals("spoken_only", result.getString("status"))
        assertEquals("unavailable", result.getString("surface"))
        assertEquals(2, result.getJSONArray("options").length())
    }

    @Test fun `search with a phoneless match is an honest no_number`() = runTest {
        provider.contacts = listOf(Contact(9L, "Маша", emptyList()))

        val result = search("маша")

        assertFalse(result.getBoolean("ok"))
        assertEquals("no_number", result.getString("status"))
    }

    @Test fun `schemas declare the query contract the tools read`() {
        val functions = contributor.schemas().associate {
            it.getJSONObject("function").getString("name") to it.getJSONObject("function")
        }

        assertEquals(
            setOf(ContactsToolContributor.TOOL_SEARCH, ContactsToolContributor.TOOL_NAVIGATE),
            functions.keys,
        )
        for (name in listOf(ContactsToolContributor.TOOL_SEARCH, ContactsToolContributor.TOOL_NAVIGATE)) {
            val parameters = functions.getValue(name).getJSONObject("parameters")
            assertTrue("schema for $name must declare query", parameters.getJSONObject("properties").has("query"))
            assertEquals(
                listOf("query"),
                (0 until parameters.getJSONArray("required").length())
                    .map { parameters.getJSONArray("required").getString(it) },
            )
        }
    }

    @Test fun `search executes through the schema-declared keys`() = runTest {
        provider.contacts = listOf(contact(1L, "Маша", "+79161234567"))
        val properties = contributor.schemas()
            .first { it.getJSONObject("function").getString("name") == ContactsToolContributor.TOOL_SEARCH }
            .getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
        val keys = mutableListOf<String>()
        val iterator = properties.keys()
        while (iterator.hasNext()) keys += iterator.next()
        val queryArgs = JSONObject()
        for (key in keys) queryArgs.put(key, "маша")

        val result = JSONObject(
            contributor.execute(call(ContactsToolContributor.TOOL_SEARCH), queryArgs)!!,
        )

        assertEquals("found", result.getString("status"))
    }

    @Test fun `schemas agree with supports and execute`() = runTest {
        val names = contributor.schemas().map { it.getJSONObject("function").getString("name") }

        assertEquals(
            setOf(ContactsToolContributor.TOOL_SEARCH, ContactsToolContributor.TOOL_NAVIGATE),
            names.toSet(),
        )
        for (name in names) assertTrue(contributor.supports(name))
        assertFalse(contributor.supports("no_such_tool"))
        assertNull(contributor.execute(call("no_such_tool"), args("маша")))
        assertFalse(contributor.offeredInAutomation)
    }

    // A pick list with no driver in front of it would leak into the next real conversation.
    @Test fun `automation turns neither advertise nor execute contact tools`() = runTest {
        val tools = AgentFeatureTools(setOf(contributor))

        assertFalse(tools.advertised(ContactsToolContributor.TOOL_SEARCH, includeAutomationTools = false))
        assertFalse(tools.advertised(ContactsToolContributor.TOOL_NAVIGATE, includeAutomationTools = false))
        assertNull(tools.execute(call(ContactsToolContributor.TOOL_SEARCH), args("маша"), allowAutomationTools = false))
        assertNull(tools.execute(call(ContactsToolContributor.TOOL_NAVIGATE), args("маша"), allowAutomationTools = false))
        assertTrue(tools.advertised(ContactsToolContributor.TOOL_SEARCH, includeAutomationTools = true))
        assertTrue(tools.advertised(ContactsToolContributor.TOOL_NAVIGATE, includeAutomationTools = true))
    }

    /**
     * Behaves like the real provider for the contributor's needs: ranks by the query and honours
     * the limit, so a dropped query or a dead fallback would surface here.
     */
    private class FakeContactsProvider : ContactsProvider {
        var contacts: List<Contact> = emptyList()
        var failure: Throwable? = null
        val queries = mutableListOf<String>()
        var lastLimit: Int? = null
        var lastIncludeAddresses: Boolean? = null

        override suspend fun search(query: String, limit: Int, includeAddresses: Boolean): Result<List<Contact>> {
            queries += query
            lastLimit = limit
            lastIncludeAddresses = includeAddresses
            return failure?.let { Result.failure(it) }
                ?: Result.success(ContactNormalizer.rank(contacts, query).take(limit.coerceAtLeast(1)))
        }

        override suspend fun details(contactId: Long): Result<Contact?> {
            return failure?.let { Result.failure(it) }
                ?: Result.success(contacts.firstOrNull { it.id == contactId })
        }
    }

    private class FakeChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
        val shown = mutableListOf<ChoiceSession>()

        override fun isAvailable(): Boolean = true

        override fun show(session: ChoiceSession): Boolean {
            shown += session
            return showResult
        }

        override fun hide(choiceId: String) = Unit
    }
}
