package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.capabilities.phone.CallTool
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.memory.MemoryStore
import com.bydmate.app.assistant.memory.RememberTool
import com.bydmate.app.assistant.ports.NameHint
import com.bydmate.app.assistant.ports.NameHintsPort
import com.bydmate.app.assistant.services.MemoryService
import com.bydmate.app.assistant.tools.ToolResult
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A saved misheard form in the lookup tools and in `remember`: the model is handed every saved
 * candidate and chooses; the app never picks a name.
 */
class MisheardNameLookupTest {

    private val saved = NameHintsPort {
        listOf(
            NameHint("n1", "Ouiam", listOf("wie hem")),
            NameHint("n2", "Wiam", listOf("we am", "Wie hem")),
            NameHint("n3", "Noor", listOf("noer")),
        )
    }

    private fun hint(result: ToolResult) = JSONObject(result.json).getString("hint")

    private fun assertNamesBothCandidates(result: ToolResult) {
        val hint = hint(result)
        assertTrue(hint, hint.contains("Ouiam, Wiam"))
        assertFalse("an unrelated name is not a candidate: $hint", hint.contains("Noor"))
    }

    private fun callTool(ports: FakePorts) = CallTool(ports.contacts, ports.places, ports.dialer, saved)

    @Test
    fun `calling a saved misheard form names every candidate and searches no place`() = runTest {
        for (args in listOf("""{"name":"Wie hem?"}""", """{"name":"Wie hem?","kind":"contact"}""")) {
            val ports = FakePorts()
            val tool = callTool(ports)
            val scope = ScopeFixture()

            val result = tool.execute(validatedArgs(tool, args), scope.context())

            assertEquals(args, "not_found", result.status)
            assertNamesBothCandidates(result)
            assertTrue(args, ports.places.searchRequests.isEmpty())
            assertNull(scope.scope.pendingDial())
        }
    }

    @Test
    fun `calling a saved misheard form as a place still searches places`() = runTest {
        val ports = FakePorts()
        val tool = callTool(ports)

        tool.execute(validatedArgs(tool, """{"name":"wie hem","kind":"place"}"""), ScopeFixture().context())

        assertEquals(1, ports.places.searchRequests.size)
    }

    @Test
    fun `calling an unsaved name without a kind still reaches the place`() = runTest {
        val ports = FakePorts()
        val tool = callTool(ports)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn Damrak"}"""),
            ScopeFixture().context(),
        )

        assertEquals("needs_confirmation", result.status)
        assertEquals(1, ports.places.searchRequests.size)
        val hint = hint(result)
        assertTrue(hint, hint.startsWith("Ask \"Call "))
        assertTrue("a found place must not hide a misheard person: $hint", hint.contains("No contact matched"))
    }

    @Test
    fun `remember on a full name list never points at entries to forget`() = runTest {
        val store = MemoryStore(FakeSharedPreferences())
        repeat(MemoryStore.MAX_NAMES) { store.saveName(null, "Name$it", emptyList()) }
        val tool = RememberTool(MemoryService(store))

        val result = tool.execute(
            validatedArgs(tool, """{"text":"Ouiam","heard":"wie hem"}"""),
            ScopeFixture().context(),
        )

        assertEquals("memory_full", result.status)
        assertFalse(hint(result), hint(result).contains("n1"))
    }

    @Test
    fun `a heard form keeps no comma because Settings separates forms with it`() {
        val store = MemoryStore(FakeSharedPreferences())

        store.addHeardName("Ouiam", "Wie, hem")

        assertEquals(listOf("Wie hem"), store.names().single().heard)
    }

    @Test
    fun `contact details miss names the saved candidates`() = runTest {
        val tool = ContactDetailsTool(FakePorts().contacts, saved)

        val result = tool.execute(validatedArgs(tool, """{"query":"wie hem"}"""), ScopeFixture().context())

        assertEquals("not_found", result.status)
        assertNamesBothCandidates(result)
    }

    @Test
    fun `remember with heard saves the name and what was heard`() = runTest {
        val store = MemoryStore(FakeSharedPreferences())
        val tool = RememberTool(MemoryService(store))

        val result = tool.execute(
            validatedArgs(tool, """{"text":"Ouiam","heard":"wie hem"}"""),
            ScopeFixture(driverSource = "yes, remember that").context(),
        )

        assertEquals("saved", result.status)
        assertEquals("n1", JSONObject(result.json).getString("id"))
        assertEquals(listOf(NameHint("n1", "Ouiam", listOf("wie hem"))), store.names())
        assertTrue("a misheard name is not also stored as a fact", store.facts().isEmpty())
    }

    @Test
    fun `remember rejects heard together with id or applies_to`() = runTest {
        val store = MemoryStore(FakeSharedPreferences())
        val tool = RememberTool(MemoryService(store))

        for (extra in listOf(""""id":"n1"""", """"applies_to":"seat"""")) {
            val result = tool.execute(
                validatedArgs(tool, """{"text":"Ouiam","heard":"wie hem",$extra}"""),
                ScopeFixture().context(),
            )

            assertEquals(extra, "invalid_args", result.status)
        }
        assertTrue(store.snapshot().isEmpty)
    }

    @Test
    fun `remember with heard is blocked in a turn that received untrusted content`() = runTest {
        val store = MemoryStore(FakeSharedPreferences())
        val tool = RememberTool(MemoryService(store))
        val scope = ScopeFixture()
        scope.memoryGuard.markTainted()

        val result = tool.execute(
            validatedArgs(tool, """{"text":"Ouiam","heard":"wie hem"}"""),
            scope.context(),
        )

        assertEquals("blocked_untrusted", result.status)
        assertTrue(store.names().isEmpty())
    }
}
