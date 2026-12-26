package com.bydmate.app.agent.contacts

import io.mockk.every
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config


/**
 * U4 PBAP source containment: unavailable/disabled Bluetooth is an empty list (never a throw),
 * only the right phone is asked (at most three devices), successes cache for the TTL and
 * failures only briefly.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PbapContactsSourceTest : PbapContactsSourceFixture() {
    @Test fun `missing adapter yields empty without touching a socket`() {
        source = newSource(null)
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertTrue(attemptedDevices.isEmpty())
    }

    @Test fun `disabled adapter yields empty without touching a socket`() {
        source = newSource(adapterOf(enabled = false, device("AA:00:00:00:00:01")))
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertTrue(attemptedDevices.isEmpty())
    }

    @Test fun `no bonded and no connected devices yields empty`() {
        source = newSource(adapterOf(enabled = true))
        runBlocking {
            assertEquals(emptyList<Contact>(), source.contacts())
        }
        assertTrue(attemptedDevices.isEmpty())
    }

    @Test fun `successful fetch returns parsed contacts`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
    }

    @Test fun `only the connected phone is asked, not the other bonded ones`() {
        connectedNow = setOf("AA:00:00:00:00:02")
        source = newSource(
            adapterOf(
                enabled = true,
                device("AA:00:00:00:00:01"),
                device("AA:00:00:00:00:02"),
                device("AA:00:00:00:00:03"),
            ),
        )
        obexResult = null
        runBlocking { source.contacts() }
        assertEquals(setOf("AA:00:00:00:00:02"), attemptedDevices.toSet())
    }

    @Test fun `with no known connection and two bonded phones nobody is asked`() {
        source = newSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))

        assertEquals(emptyList<String>(), source.names())
        assertTrue(attemptedDevices.isEmpty())
    }

    @Test fun `with no known connection the phone paired with the link is asked`() {
        source = newSource(adapterOf(enabled = true, device(phoneA), device(phoneB)))
        source.pairedAddress = { phoneB.lowercase() }

        assertEquals(listOf("Иван PBAP"), source.names())
        assertEquals(listOf(phoneB), attemptedDevices.toList())
    }

    @Test fun `a device that is not a phone is never asked`() {
        // The only bonded device, then a connected and paired one.
        source = newSource(adapterOf(enabled = true, notAPhone(phoneA)))
        source.names()
        connectedNow = setOf(phoneA)
        source.pairedAddress = { phoneA }
        source.names()

        assertTrue("$attemptedDevices", attemptedDevices.isEmpty())
    }

    @Test fun `second obex uuid is tried after the first socket fails to connect`() {
        val addr = "AA:00:00:00:00:01"
        val failing = FakeSocket(addr, connectError = IOException("refused"))
        var first = true
        source = newSource(adapterOf(enabled = true, device(addr)))
        source.socketFactory = { dev, uuid ->
            attemptedDevices += dev.address
            attemptedUuids += uuid
            if (first) {
                first = false
                failing.mock
            } else {
                socketFor(dev.address).mock
            }
        }
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
        assertEquals(PbapObexClient.SERVICE_UUIDS, attemptedUuids)
    }

    @Test fun `socket factory security errors are contained`() {
        source = newSource(adapterOf(enabled = true, device(phoneA)))
        source.socketFactory = { _, _ -> throw SecurityException("denied") }
        runBlocking {
            val outcome = source.load()
            assertTrue("$outcome", (outcome as ContactsLayerOutcome.Failed).error is PhonebookUnavailable)
        }
    }

    @Test fun `successful result is cached until the ttl boundary then refetched`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            source.contacts()
            val callsAfterFirst = attemptedDevices.size
            source.contacts()
            assertEquals(callsAfterFirst, attemptedDevices.size)
            now += PbapContactsSource.CACHE_TTL_MS
            source.contacts()
            assertEquals(callsAfterFirst, attemptedDevices.size)
            now += 1
            source.contacts()
            assertTrue(attemptedDevices.size > callsAfterFirst)
        }
    }

    @Test fun `a lookup after a failed fetch asks the phone again and never reports an empty phonebook`() {
        source = newSource(adapterOf(enabled = true, device(phoneA)))
        obexResult = null
        runBlocking {
            val first = source.load()
            val calls = attemptedDevices.size
            val second = source.load()
            assertTrue("$first", (first as ContactsLayerOutcome.Failed).error is PhonebookUnavailable)
            assertTrue("$second", (second as ContactsLayerOutcome.Failed).error is PhonebookUnavailable)
            assertEquals(calls * 2, attemptedDevices.size)

            obexResult = byteArrayOf(1, 2, 3)
            assertEquals(listOf("Иван PBAP"), source.load().names())
        }
    }

    @Test fun `a prewarm leaves the phone alone for thirty seconds after a failed fetch`() = runTest {
        source = newSource(adapterOf(enabled = true, device(phoneA)), StandardTestDispatcher(testScheduler))
        obexResult = null
        assertEquals(false, source.prewarm())
        val calls = attemptedDevices.size

        now += PbapContactsSource.FAILURE_RETRY_MS
        assertEquals(false, source.prewarm())
        assertEquals(calls, attemptedDevices.size)

        now += 1
        obexResult = byteArrayOf(1, 2, 3)
        assertEquals(true, source.prewarm())
        assertEquals(calls + 1, attemptedDevices.size)
    }

    // An empty parse answers this lookup but is not a 5-minute success: both UUIDs are tried and
    // the next lookup asks again.
    @Test fun `empty parsed phonebook retries both uuids and is not cached as a phonebook`() {
        source = newSource(adapterOf(enabled = true, device(phoneA)))
        parserContacts = emptyList()
        runBlocking {
            assertEquals(emptyList<String>(), source.load().names())
            assertEquals(PbapObexClient.SERVICE_UUIDS, attemptedUuids.toList())
            parserContacts = listOf(stubContact("Иван PBAP"))
            assertEquals(listOf("Иван PBAP"), source.load().names())
        }
    }

    @Test fun `successful fetch closes its socket`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            assertEquals(listOf("Иван PBAP"), source.contacts().map { it.name })
        }
        assertTrue("finally must close the socket", sockets.isNotEmpty() && sockets.all { it.closed.get() })
    }

    @Test fun `the call history budget stays ten seconds`() {
        assertEquals(10_000L, PbapContactsSource.TOTAL_TIMEOUT_MS)
    }

    @Test fun `clearCache forces a refetch inside the ttl`() {
        source = newSource(adapterOf(enabled = true, device("AA:00:00:00:00:01")))
        runBlocking {
            source.contacts()
            val calls = attemptedDevices.size
            source.clearCache()
            source.contacts()
            assertTrue(attemptedDevices.size > calls)
        }
    }
}
