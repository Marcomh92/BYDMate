package com.bydmate.app.assistant.services

import android.Manifest
import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.call.AndroidCallStarter
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.signals.CallActivityProbe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * [ContactsService] + [DialerService] over fakes (P3-U3): verified numbers only, English
 * labels, permission mapping, the four-way dial outcome mapping and the side-effect-free
 * preflight. Adversarial angles: digit-less stored numbers, non-numeric detail ids that must
 * never reach the provider, and a throwing starter that must not fake success.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ContactsDialerServicesTest {

    /**
     * [CallActivityProbe.inCall] is process-wide static state: `AndroidCallStatePort.refresh`
     * (run by other suites in the same fork) republishes it as a closure over that port's
     * state, and a leaked `true` makes [DialerService] take the dial-during-call path for
     * every test here. No test in this file sets the probe; reset it around each test
     * (save/restore, as in `CallsReadinessW15Test`) so the leak cannot reach this suite.
     * Production hardening of the port is handled separately.
     */
    private var previousInCall: () -> Boolean = { false }

    @Before
    fun resetCallProbe() {
        previousInCall = CallActivityProbe.inCall
        CallActivityProbe.inCall = { false }
    }

    @After
    fun restoreCallProbe() {
        CallActivityProbe.inCall = previousInCall
    }

    private class FakeProvider : ContactsProvider {
        var searchResult: Result<List<Contact>> = Result.success(emptyList())
        var detailsResult: Result<Contact?> = Result.success(null)
        var searchCalls = 0
        var detailsCalls = 0

        /** When true, [searchWithDeadline] reports the phonebook still loading (D1.4). */
        var loading = false
        val searchDeadlines = mutableListOf<Long>()

        override suspend fun searchWithDeadline(
            query: String,
            limit: Int,
            includeAddresses: Boolean,
            deadlineMs: Long,
        ): com.bydmate.app.agent.contacts.ContactsSearchResult {
            searchCalls++
            searchDeadlines += deadlineMs
            if (loading) return com.bydmate.app.agent.contacts.ContactsSearchResult.Loading
            return searchResult.fold(
                onSuccess = { com.bydmate.app.agent.contacts.ContactsSearchResult.Matches(it) },
                onFailure = { com.bydmate.app.agent.contacts.ContactsSearchResult.Failure(it) },
            )
        }

        override suspend fun search(
            query: String,
            limit: Int,
            includeAddresses: Boolean,
        ): Result<List<Contact>> {
            searchCalls++
            return searchResult
        }

        override suspend fun details(contactId: Long): Result<Contact?> {
            detailsCalls++
            return detailsResult
        }
    }

    private class FakeStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
        val started = mutableListOf<String>()

        override suspend fun start(number: String): CallOutcome {
            started += number
            return outcome
        }
    }

    private fun phone(number: String, normalized: String, type: Int, label: String? = null) =
        ContactPhone(number = number, normalized = normalized, type = type, typeLabel = label)

    private fun contact(
        id: Long = 7,
        name: String = "Anna de Vries",
        phones: List<ContactPhone> = emptyList(),
    ) = Contact(id = id, name = name, phones = phones)

    // --- ContactsService ---

    @Test
    fun `details keeps only verified numbers with English labels`() = runTest {
        val provider = FakeProvider()
        provider.detailsResult = Result.success(
            contact(
                phones = listOf(
                    phone("+31 (0)20 123 4821", "+31201234821", Phone.TYPE_MOBILE),
                    phone("displaaay", "no-digits-here", Phone.TYPE_HOME),
                    phone("blank", "   ", Phone.TYPE_WORK),
                    phone("020 111", "020111", Phone.TYPE_CUSTOM, label = "  Cabin phone "),
                    phone("020 222", "020222", Phone.TYPE_FAX_HOME),
                ),
            ),
        )
        val service = ContactsService(provider)

        val outcome = service.details("7") as ContactDetailsOutcome.Found

        assertEquals(
            listOf("mobile", "Cabin phone", null),
            outcome.contact.numbers.map { it.label },
        )
        // D6.2: the verified number is the raw stored number as read (trimmed), never the
        // normalized matching key - "+31 (0)20 ..." must not collapse to "+3120...".
        assertEquals(
            listOf("+31 (0)20 123 4821", "020 111", "020 222"),
            outcome.contact.numbers.map { it.number },
        )
    }

    // D6.2 regression (the in-car +7 defect): a Dutch national stored number whose matching
    // key is rewritten to +7 stays exactly as stored, whitespace trimmed, for the dialer.
    @Test
    fun `details keeps the raw stored dutch number never the plus seven matching key`() = runTest {
        val provider = FakeProvider()
        provider.detailsResult = Result.success(
            contact(
                phones = listOf(
                    phone("  06-12345678 ", "+70612345678", Phone.TYPE_MOBILE),
                    phone("0031 6 1234 5678", "+31612345678", Phone.TYPE_HOME),
                ),
            ),
        )
        val service = ContactsService(provider)

        val outcome = service.details("7") as ContactDetailsOutcome.Found

        assertEquals(
            listOf("06-12345678", "0031 6 1234 5678"),
            outcome.contact.numbers.map { it.number },
        )
    }

    // D1.2/D1.4: the deadline-aware search passes Loading through unchanged (also at a
    // non-positive limit, where matches would be emptied but loading still surfaces), and
    // the caller's deadline reaches the provider untouched.
    @Test
    fun `search passes loading through with the caller deadline even at a zero limit`() = runTest {
        val provider = FakeProvider()
        provider.loading = true
        val service = ContactsService(provider)

        assertEquals(
            ContactSearchOutcome.Loading,
            service.search("Anna", limit = 5, deadlineMs = 123_456L),
        )
        assertEquals(
            ContactSearchOutcome.Loading,
            service.search("Anna", limit = 0, deadlineMs = 123_456L),
        )
        assertEquals(listOf(123_456L, 123_456L), provider.searchDeadlines)
    }

    @Test
    fun `details with a non-numeric id is not_found without calling the provider`() = runTest {
        val provider = FakeProvider()
        val service = ContactsService(provider)

        assertEquals(
            ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND),
            service.details("c1"),
        )
        assertEquals(0, provider.detailsCalls)
    }

    @Test
    fun `search permission denial maps to permission_denied and other failures to failed`() = runTest {
        val provider = FakeProvider()
        val service = ContactsService(provider)

        provider.searchResult = Result.failure(SecurityException("READ_CONTACTS denied"))
        assertEquals(
            ContactSearchOutcome.Failure(PortFailure.PERMISSION_DENIED),
            service.search("Anna", limit = 5),
        )

        provider.searchResult = Result.failure(IllegalStateException("cursor closed"))
        assertEquals(
            ContactSearchOutcome.Failure(PortFailure.FAILED),
            service.search("Anna", limit = 5),
        )
    }

    @Test
    fun `search with a non-positive limit still checks permission but returns no matches`() = runTest {
        val provider = FakeProvider()
        provider.searchResult = Result.success(listOf(contact()))
        val service = ContactsService(provider)

        val outcome = service.search("Anna", limit = 0) as ContactSearchOutcome.Matches

        assertEquals(1, provider.searchCalls)
        assertTrue(outcome.matches.isEmpty())
        assertEquals(0, outcome.totalFound)
    }

    @Test
    fun `details for a missing contact is not_found`() = runTest {
        val provider = FakeProvider()
        provider.detailsResult = Result.success(null)
        val service = ContactsService(provider)

        assertEquals(
            ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND),
            service.details("42"),
        )
    }

    // --- DialerService.dial ---

    private fun dialerWith(starter: CallStarter, context: Context = mockk(relaxed = true)): DialerService {
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        return DialerService(context, resolver)
    }

    @Test
    fun `dial maps the four starter outcomes honestly`() = runTest {
        val started = FakeStarter(CallOutcome.Started)
        assertEquals(DialOutcome.CallPlaced, dialerWith(started).dial("+31 20 123 4821"))
        assertEquals(listOf("+31201234821"), started.started)

        val tap = FakeStarter(CallOutcome.NeedsUserTap("dial screen"))
        assertEquals(DialOutcome.DialOpened, dialerWith(tap).dial("0201234821"))

        val denied = FakeStarter(CallOutcome.Failed(AndroidCallStarter.REASON_PERMISSION_DENIED))
        assertEquals(DialOutcome.PermissionDenied, dialerWith(denied).dial("0201234821"))

        val failed = FakeStarter(CallOutcome.Failed("no_receiver"))
        assertEquals(DialOutcome.Failed, dialerWith(failed).dial("0201234821"))
    }

    @Test
    fun `dial with a digitless number fails before touching the starter`() = runTest {
        val starter = FakeStarter()

        assertEquals(DialOutcome.Failed, dialerWith(starter).dial("no digits"))
        assertTrue(starter.started.isEmpty())
    }

    @Test
    fun `a throwing starter reports failed never fake success`() = runTest {
        val throwing = object : CallStarter {
            override suspend fun start(number: String): CallOutcome = error("boom")
        }

        assertEquals(DialOutcome.Failed, dialerWith(throwing).dial("0201234821"))
    }

    // --- DialerService.preflight (Robolectric context) ---

    @Test
    fun `preflight without call permission is permission denied and dials nothing`() = runTest {
        val context: Context = ApplicationProvider.getApplicationContext()
        val starter = FakeStarter()
        val service = dialerWith(starter, context)

        assertEquals(DialPreflight.PermissionDenied, service.preflight("0201234821"))
        assertTrue(starter.started.isEmpty())
    }

    @Test
    fun `preflight with a digitless number fails side-effect free`() = runTest {
        val context: Context = ApplicationProvider.getApplicationContext()
        val starter = FakeStarter()
        val service = dialerWith(starter, context)

        assertEquals(DialPreflight.Failed, service.preflight("abc"))
        assertTrue(starter.started.isEmpty())
    }

    @Test
    fun `preflight with permission but no call-capable account reports the dial screen state`() = runTest {
        val context: Context = ApplicationProvider.getApplicationContext()
        shadowOf(context.applicationContext as android.app.Application)
            .grantPermissions(Manifest.permission.CALL_PHONE)
        val starter = FakeStarter()
        val service = dialerWith(starter, context)

        val outcome = service.preflight("0201234821")

        // Robolectric has no call-capable account and no dialer activity installed:
        // the honest answer is either the dial-screen path it cannot resolve (DialScreenOnly),
        // or Failed when even that intent does not resolve — but never DirectCall, never
        // PermissionDenied (the permission was granted), and never an actual dial.
        assertFalse("permission granted, so never permission denied", outcome == DialPreflight.PermissionDenied)
        assertFalse("no call-capable account, so never a direct call", outcome is DialPreflight.DirectCall)
        assertTrue(
            "expected DialScreenOnly or Failed, got $outcome",
            outcome is DialPreflight.DialScreenOnly || outcome == DialPreflight.Failed,
        )
        assertTrue(starter.started.isEmpty())
    }

    // --- phoneTypeLabel (ported from the deleted v1 contact results; P4-T1) ---

    @Test fun `phoneTypeLabel maps the stored provider types to stable English labels`() {
        assertEquals("mobile", phoneTypeLabel(phone("+31 6 1", "+3161", Phone.TYPE_MOBILE)))
        assertEquals("home", phoneTypeLabel(phone("020 1", "0201", Phone.TYPE_HOME)))
        assertEquals("work", phoneTypeLabel(phone("020 2", "0202", Phone.TYPE_WORK)))
        assertEquals("main", phoneTypeLabel(phone("020 3", "0203", Phone.TYPE_MAIN)))
    }

    @Test fun `phoneTypeLabel trims a custom label and returns null for blank or unknown types`() {
        assertEquals("direct", phoneTypeLabel(phone("1", "1", Phone.TYPE_CUSTOM, "  direct  ")))
        assertEquals(null, phoneTypeLabel(phone("1", "1", Phone.TYPE_CUSTOM, "   ")))
        assertEquals(null, phoneTypeLabel(phone("1", "1", Phone.TYPE_CUSTOM, null)))
        assertEquals(null, phoneTypeLabel(phone("1", "1", Phone.TYPE_OTHER)))
        assertEquals(null, phoneTypeLabel(phone("1", "1", Phone.TYPE_FAX_HOME)))
    }
}
