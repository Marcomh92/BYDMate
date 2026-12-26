package com.bydmate.app.agent.contacts

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.capabilities.phone.CallTool
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.CONTACTS_UNAVAILABLE_HINT
import com.bydmate.app.assistant.services.ContactsService
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolResult
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * What `call` and `contact_details` answer for a name when the only phonebook is the phone's:
 * real PBAP source, composite provider and contacts service, scripted Bluetooth.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ContactsUnavailableLookupTest : PbapContactsSourceFixture() {

    private val ports = FakePorts()

    @Before fun grantContacts() {
        Shadows.shadowOf(ApplicationProvider.getApplicationContext<Application>())
            .grantPermissions(Manifest.permission.READ_CONTACTS)
    }

    private fun service(): ContactsService {
        val primary = mockk<ContactsProvider>()
        coEvery { primary.searchWithDeadline(any(), any(), any(), any()) } returns
            ContactsSearchResult.Matches(emptyList())
        val vendor = mockk<VendorContactsSource>()
        coEvery { vendor.load(any()) } returns ContactsLayerOutcome.Loaded(emptyList())
        return ContactsService(
            CompositeContactsProvider(context, primary, vendor, source, UnconfinedTestDispatcher()),
        )
    }

    private fun Tool.run(arguments: String): ToolResult = runBlocking {
        execute(validatedArgs(this@run, arguments), ScopeFixture().context())
    }

    private fun call(arguments: String): ToolResult =
        CallTool(service(), ports.places, ports.dialer).run(arguments)

    private fun details(name: String): ToolResult =
        ContactDetailsTool(service()).run("""{"query":"$name"}""")

    private fun assertContactsUnavailable(result: ToolResult) {
        assertEquals("unavailable", result.status)
        assertEquals(CONTACTS_UNAVAILABLE_HINT, JSONObject(result.json).getString("hint"))
    }

    private fun assertEveryLookupReportsUnavailable() {
        assertContactsUnavailable(call("""{"name":"Zyx Nobody","kind":"contact"}"""))
        assertContactsUnavailable(details("Zyx Nobody"))
        assertContactsUnavailable(call("""{"name":"Zyx Nobody"}"""))
        assertEquals("an open lookup still searches places", 1, ports.places.searchRequests.size)
        // A place match is offered exactly as with readable contacts.
        assertEquals("needs_confirmation", call("""{"name":"Albert Heijn Damrak"}""").status)
    }

    @Test fun `no phone to ask reports the contacts unavailable`() {
        source = newSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))

        assertEveryLookupReportsUnavailable()
    }

    @Test fun `a failing phone reports the contacts unavailable`() {
        source = newSource(adapterOf(enabled = true, device(phoneA)))
        obexResult = null

        assertEveryLookupReportsUnavailable()
    }

    @Test fun `a refusing phone reports the contacts unavailable`() {
        source = newSource(adapterOf(enabled = true, device(phoneA)))
        obexResult = null
        accessRefused = true

        assertEveryLookupReportsUnavailable()
    }

    @Test fun `a phone with an empty phonebook is a real not found`() {
        source = newSource(adapterOf(enabled = true, device(phoneA)))
        parserContacts = emptyList()

        assertEquals("not_found", call("""{"name":"Zyx Nobody","kind":"contact"}""").status)
        assertEquals("not_found", details("Zyx Nobody").status)
    }

    // The passenger's phone is connected and would answer "no such contact".
    @Test fun `a failing paired phone beside a passenger's phone is unavailable, not a not found`() {
        connectedNow = setOf(phoneB)
        source = newSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        source.pairedAddress = { phoneA }
        parserContacts = emptyList()
        val open = source.socketFactory
        source.socketFactory = { device, uuid ->
            if (device.address == phoneA) throw IOException("refused")
            open(device, uuid)
        }

        assertEveryLookupReportsUnavailable()
        assertTrue("$attemptedDevices", phoneB !in attemptedDevices)
    }
}
