package com.bydmate.app.assistant.capabilities.phone

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.CallHistoryFilter
import com.bydmate.app.assistant.ports.CallHistoryQueryResult
import com.bydmate.app.assistant.services.CallHistoryRecord
import com.bydmate.app.assistant.services.CallHistoryService
import com.bydmate.app.assistant.services.LinkCallLogGateway
import com.bydmate.app.assistant.services.PbapCallHistoryRead
import com.bydmate.app.assistant.services.PbapCallHistorySource
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.PhoneCallLogEntry
import com.bydmate.app.phonelink.PhoneCallLogQuery
import com.bydmate.app.phonelink.PhoneCallType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P12-T1 (plan Section 4.7.1): `call_history` reads the link call log first, falls back to
 * PBAP with an "as of" time on any link error (calls switched off gates every source, SET-03), groups
 * consecutive calls from one caller, registers contact entities (hidden callers get a ref
 * without a number), and never leaks a raw number into the model-facing name.
 */
class CallHistoryServiceTest {

    private class FakeLinkGateway(var result: LinkResult<List<PhoneCallLogEntry>>) : LinkCallLogGateway {
        val queries = mutableListOf<PhoneCallLogQuery>()

        override suspend fun query(query: PhoneCallLogQuery): LinkResult<List<PhoneCallLogEntry>> {
            queries += query
            return result
        }
    }

    private class FakePbapSource(var result: PbapCallHistoryRead) : PbapCallHistorySource {
        val reads = mutableListOf<Pair<List<PhoneCallType>, Long>>()

        override suspend fun read(types: List<PhoneCallType>, budgetMs: Long): PbapCallHistoryRead {
            reads += types to budgetMs
            return result
        }
    }

    private fun settings(linkUseCalls: Boolean = true): AssistantSettings =
        AssistantSettings(FakeSharedPreferences()).apply { setLinkUseCalls(linkUseCalls) }

    private fun readyCaps(): LinkCapabilities = LinkCapabilities(
        capabilities = mapOf(
            LinkCallsSource.CAPABILITY to LinkCapability(version = 1, state = LinkCapabilityStatus.READY),
        ),
    )

    @Suppress("LongParameterList") // test factory mirroring PhoneCallLogEntry fields
    private fun entry(
        id: String,
        type: PhoneCallType,
        tsMs: Long,
        number: String? = null,
        name: String? = null,
        contactId: String? = null,
    ): PhoneCallLogEntry = PhoneCallLogEntry(
        callId = id,
        type = type,
        tsMs = tsMs,
        durationS = 0,
        isNew = true,
        number = number,
        e164 = null,
        name = name,
        contactId = contactId,
    )

    private fun service(
        link: FakeLinkGateway,
        pbap: FakePbapSource,
        linkUseCalls: Boolean = true,
        caps: () -> LinkCapabilities = { readyCaps() },
    ): CallHistoryService = CallHistoryService(settings(linkUseCalls), caps, link, pbap)

    @Test
    fun `link source answers newest first grouped and without an as-of time`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(
                    entry("a2", PhoneCallType.MISSED, 2_000L, "+31 6 1111 4821", "Anna de Vries", "c-anna"),
                    entry("a1", PhoneCallType.MISSED, 1_000L, "+31 6 1111 4821", "Anna de Vries", "c-anna"),
                    entry("j1", PhoneCallType.MISSED, 500L, "+31 6 2222 9034", "Jan Bakker", "c-jan"),
                ),
            ),
        )
        val pbap = FakePbapSource(PbapCallHistoryRead.Unavailable)
        val entities = EntityStore()

        val result = service(link, pbap).query(CallHistoryFilter.MISSED, 10, entities, turnId = 7L)
            as CallHistoryQueryResult.Loaded

        assertNull(result.asOfMs)
        assertTrue(pbap.reads.isEmpty())
        assertEquals(listOf(PhoneCallType.MISSED, PhoneCallType.REJECTED), link.queries.single().types)
        assertEquals(50, link.queries.single().limit)
        assertEquals(2, result.entries.size)
        assertEquals("Anna de Vries", result.entries[0].name)
        assertEquals(2, result.entries[0].count)
        assertEquals("missed", result.entries[0].type)
        val contact = entities.get(result.entries[0].ref) as Entity.Contact
        assertEquals(listOf("+31 6 1111 4821"), contact.numbers.map { it.number })
        assertFalse(result.entries.toString().contains("1111"))
    }

    @Test
    fun `link failure falls back to PBAP and carries its as-of time`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Err(LinkFailure(LinkStatus.PERMISSION_MISSING)),
        )
        val pbap = FakePbapSource(
            PbapCallHistoryRead.Loaded(
                records = listOf(
                    CallHistoryRecord(PhoneCallType.MISSED, 3_000L, "+31 6 4444 2210", name = "Sanne Visser"),
                ),
                asOfMs = 9_000L,
            ),
        )

        val result = service(link, pbap).query(CallHistoryFilter.MISSED, 10, EntityStore(), turnId = 1L)
            as CallHistoryQueryResult.Loaded

        assertEquals(9_000L, result.asOfMs)
        assertEquals("Sanne Visser", result.entries.single().name)
        assertEquals(
            listOf(PhoneCallType.MISSED, PhoneCallType.REJECTED),
            pbap.reads.single().first,
        )
    }

    @Test
    fun `calls switched off gates every source and answers Unavailable`() = runTest {
        // SET-03/D-1: with calls off, neither the link log nor the PBAP fallback may be
        // read (no name or number reaches the model while calls are off).
        val link = FakeLinkGateway(LinkResult.Ok(emptyList()))
        val pbap = FakePbapSource(PbapCallHistoryRead.Loaded(emptyList(), asOfMs = 42L))

        val result = service(link, pbap, linkUseCalls = false)
            .query(CallHistoryFilter.ALL, 10, EntityStore(), turnId = 1L)

        assertEquals(CallHistoryQueryResult.Unavailable, result)
        assertTrue("the link log must not be queried while calls are off", link.queries.isEmpty())
        assertTrue("the PBAP read path is gated too while calls are off", pbap.reads.isEmpty())
    }

    @Test
    fun `both sources unavailable reports Unavailable`() = runTest {
        val link = FakeLinkGateway(LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE)))
        val pbap = FakePbapSource(PbapCallHistoryRead.Unavailable)

        val result = service(link, pbap).query(CallHistoryFilter.MISSED, 10, EntityStore(), turnId = 1L)

        assertEquals(CallHistoryQueryResult.Unavailable, result)
    }

    @Test
    fun `hidden caller gets a numberless ref and an unnamed number is masked`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(
                    entry("h1", PhoneCallType.MISSED, 3_000L),
                    entry("n1", PhoneCallType.MISSED, 2_000L, number = "+31 6 5555 7719"),
                ),
            ),
        )
        val entities = EntityStore()

        val result = service(link, FakePbapSource(PbapCallHistoryRead.Unavailable))
            .query(CallHistoryFilter.MISSED, 10, entities, turnId = 1L) as CallHistoryQueryResult.Loaded

        assertEquals("unknown caller", result.entries[0].name)
        val hidden = entities.get(result.entries[0].ref) as Entity.Contact
        assertTrue(hidden.numbers.isEmpty())
        assertEquals("number ending 7719", result.entries[1].name)
        assertFalse(result.entries[1].name.contains("5555"))
    }

    @Test
    fun `link filter excludes other types and limit applies after grouping`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(
                    entry("o1", PhoneCallType.OUTGOING, 4_000L, "+31 6 9999 1111", "Piet Smit"),
                    entry("a2", PhoneCallType.MISSED, 3_000L, "+31 6 1111 4821", "Anna de Vries"),
                    entry("a1", PhoneCallType.MISSED, 2_000L, "+31 6 1111 4821", "Anna de Vries"),
                    entry("m1", PhoneCallType.MISSED, 1_000L, "+31 6 2222 9034", "Jan Bakker"),
                ),
            ),
        )

        val result = service(link, FakePbapSource(PbapCallHistoryRead.Unavailable))
            .query(CallHistoryFilter.MISSED, 1, EntityStore(), turnId = 1L) as CallHistoryQueryResult.Loaded

        assertEquals(1, result.entries.size)
        assertEquals("Anna de Vries", result.entries[0].name)
        assertEquals(2, result.entries[0].count)
    }

    @Test
    fun `limit is clamped to the schema range`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(
                    entry("a1", PhoneCallType.MISSED, 2_000L, "+31 6 1111 4821", "Anna de Vries"),
                    entry("j1", PhoneCallType.MISSED, 1_000L, "+31 6 2222 9034", "Jan Bakker"),
                ),
            ),
        )
        val svc = service(link, FakePbapSource(PbapCallHistoryRead.Unavailable))

        val zero = svc.query(CallHistoryFilter.MISSED, 0, EntityStore(), turnId = 1L)
            as CallHistoryQueryResult.Loaded
        assertEquals(1, zero.entries.size)

        val huge = svc.query(CallHistoryFilter.MISSED, 999, EntityStore(), turnId = 1L)
            as CallHistoryQueryResult.Loaded
        assertEquals(2, huge.entries.size)
    }

    @Test
    fun `rejected calls pass the missed filter and report as missed`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(entry("r1", PhoneCallType.REJECTED, 2_000L, "+31 6 1111 4821", "Anna de Vries")),
            ),
        )

        val result = service(link, FakePbapSource(PbapCallHistoryRead.Unavailable))
            .query(CallHistoryFilter.MISSED, 10, EntityStore(), turnId = 1L) as CallHistoryQueryResult.Loaded

        assertEquals(1, result.entries.size)
        assertEquals("missed", result.entries[0].type)
    }

    @Test
    fun `caller first seen unnamed reuses its ref and upgrades when the name arrives`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(entry("n1", PhoneCallType.MISSED, 2_000L, number = "+31 6 5555 7719")),
            ),
        )
        val svc = service(link, FakePbapSource(PbapCallHistoryRead.Unavailable))
        val entities = EntityStore()

        val first = svc.query(CallHistoryFilter.MISSED, 10, entities, turnId = 1L)
            as CallHistoryQueryResult.Loaded
        assertEquals("number ending 7719", first.entries[0].name)

        link.result = LinkResult.Ok(
            listOf(
                entry(
                    "n2",
                    PhoneCallType.MISSED,
                    3_000L,
                    number = "+31 6 5555 7719",
                    name = "Sanne Visser",
                ),
            ),
        )
        val second = svc.query(CallHistoryFilter.MISSED, 10, entities, turnId = 2L)
            as CallHistoryQueryResult.Loaded

        assertEquals(first.entries[0].ref, second.entries[0].ref)
        assertEquals("Sanne Visser", second.entries[0].name)
        val contact = entities.get(second.entries[0].ref) as Entity.Contact
        assertEquals("Sanne Visser", contact.name)
        assertEquals(listOf("+31 6 5555 7719"), contact.numbers.map { it.number })
    }

    private fun clockTime(ms: Long): String =
        DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
            .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    @Test
    fun `call_history tool reports calls with as_of only for the PBAP source`() = runTest {
        val scope = ScopeFixture()
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(entry("a1", PhoneCallType.MISSED, 3_600_000L, "+31 6 1111 4821", "Anna de Vries")),
            ),
        )
        val tool = CallHistoryTool(service(link, FakePbapSource(PbapCallHistoryRead.Unavailable)))

        val linked = tool.execute(validatedArgs(tool, """{"filter":"missed"}"""), scope.context())
        val linkedJson = JSONObject(linked.json)
        assertEquals("calls", linked.status)
        assertTrue(linkedJson.isNull("as_of"))
        val calls = linkedJson.getJSONArray("calls")
        assertEquals(1, calls.length())
        assertEquals("Anna de Vries", calls.getJSONObject(0).getString("name"))
        assertEquals("missed", calls.getJSONObject(0).getString("type"))
        assertEquals(clockTime(3_600_000L), calls.getJSONObject(0).getString("at"))
        assertEquals(1, calls.getJSONObject(0).getInt("count"))
        assertFalse(linked.json.contains("4821"))

        val pbapTool = CallHistoryTool(
            service(
                FakeLinkGateway(LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))),
                FakePbapSource(
                    PbapCallHistoryRead.Loaded(
                        listOf(CallHistoryRecord(PhoneCallType.MISSED, 3_600_000L, "+31 6 1111 4821", name = "Anna")),
                        asOfMs = 7_200_000L,
                    ),
                ),
                caps = { LinkCapabilities() },
            ),
        )
        val pbaped = pbapTool.execute(validatedArgs(pbapTool, """{"filter":"missed"}"""), scope.nextTurn().context())
        assertEquals(clockTime(7_200_000L), JSONObject(pbaped.json).getString("as_of"))
    }

    @Test
    fun `call_history is offered only when a call source is available and fails honestly without one`() = runTest {
        val tool = CallHistoryTool(
            service(
                FakeLinkGateway(LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))),
                FakePbapSource(PbapCallHistoryRead.Unavailable),
                caps = { LinkCapabilities() },
            ),
        )

        assertFalse(
            tool.available(AvailabilityContext(ToolOrigin.VOICE, CapabilityAvailability())),
        )
        assertTrue(
            tool.available(
                AvailabilityContext(
                    ToolOrigin.VOICE,
                    CapabilityAvailability(pbapCalls = true),
                ),
            ),
        )
        val result = tool.execute(validatedArgs(tool, """{"filter":"missed"}"""), ScopeFixture().context())
        assertEquals("phone_unavailable", result.status)
    }
}
