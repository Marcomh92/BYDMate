package com.bydmate.app.assistant.services

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsLayerOutcome
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.agent.contacts.VendorContactsSource
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D1.5 prewarm triggers over the real [PbapContactsSource]/[VendorContactsSource] single-flight
 * caches: session start, ACL connect + 30 s, once per TTL, no phone no prewarm, and an ACL
 * disconnect cancelling the pending/running prewarm and dropping the vendor cache. Virtual
 * time drives the delayed trigger; the in-flight disconnect case blocks a real resolver latch.
 * Review follow-up: both triggers are gated on `contactsPrewarmAllowed` (READ_CONTACTS plus
 * the assistant voice/agent enablement predicate), and an ACL connect drops the vendor cache
 * synchronously before scheduling the delayed prewarm — cancelling an in-flight vendor fetch
 * — so a reconnect refetches the vendor layer even while its cache was still fresh. The
 * fixture invokes the PBAP ACL callbacks directly, so connect tests first call
 * `pbap.clearCache()` themselves — exactly what the production receiver does before it
 * notifies the prewarmer — keeping both layers' reconnect behavior production-shaped.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ContactsPrewarmerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Real sources with counting/blocking seams; the mutable vars steer time and connectivity. */
    private inner class Fixture(dispatcher: CoroutineDispatcher, blockVendor: CountDownLatch? = null) {
        var vendorNow = 500_000L
        var pbapNow = 500_000L
        var connected = true

        // Counted on fetch threads, read on the test thread: atomic.
        val queries = AtomicInteger(0)
        val attempts = AtomicInteger(0)
        val vendorStarted = CountDownLatch(1)

        val vendorResolver = mockk<ContentResolver> {
            every { query(any<Uri>(), any(), any(), any(), any()) } answers {
                queries.incrementAndGet()
                vendorStarted.countDown()
                blockVendor?.await(10, TimeUnit.SECONDS)
                MatrixCursor(arrayOf("display_name", "number")).apply {
                    addRow(arrayOf("Anna de Vries", "+31612345678"))
                }
            }
        }

        val vendor: VendorContactsSource = VendorContactsSource(context, dispatcher).apply {
            contentResolver = vendorResolver
            packageManager = mockk<PackageManager>()
            authorityProvider = { listOf("vendor.flat") }
            nowMs = { vendorNow }
        }

        private val device = mockk<BluetoothDevice> { every { address } returns "AA:00:00:00:00:01" }
        private val adapter = mockk<BluetoothAdapter> {
            every { isEnabled } returns true
            every { bondedDevices } returns setOf(device)
            every { cancelDiscovery() } returns true
            every { getRemoteDevice(any<String>()) } returns device
            every { getProfileConnectionState(any()) } returns BluetoothProfile.STATE_DISCONNECTED
        }

        val pbap: PbapContactsSource = PbapContactsSource(
            context,
            dispatcher,
            CoroutineScope(SupervisorJob() + dispatcher),
        ).apply {
            adapterProvider = { adapter }
            connectedAddresses = { if (connected) setOf("AA:00:00:00:00:01") else emptySet() }
            socketFactory = { _, _ ->
                attempts.incrementAndGet()
                mockk<BluetoothSocket> {
                    every { connect() } answers { Unit }
                    every { close() } answers { Unit }
                    every { inputStream } returns ByteArrayInputStream(byteArrayOf(1))
                    every { outputStream } returns ByteArrayOutputStream()
                }
            }
            obexClientFactory = {
                mockk {
                    every { fetchPhonebook(any(), any()) } returns byteArrayOf(1, 2, 3)
                }
            }
            vCardParser = {
                listOf(Contact(0, "Anna de Vries", listOf(ContactPhone("+31612345678", "+31612345678", 2))))
            }
            nowMs = { pbapNow }
        }

        // Gate seams for the review follow-up: the prewarmer reads the permission through
        // this stub context (both check verbs, as ContextCompat may bottom out on either)
        // and the enablement predicate through real AssistantSettings, so a test flips a
        // gate already-installed prewarmer actually consults. The voice switch and voice
        // language live in the fake prefs (their production home); the agent flag rides
        // the production wiring — a mocked SettingsRepository answering isAgentEnabled(),
        // the Room-backed source Hilt provides — never a voice-prefs entry.
        var contactsPermissionGranted = true
        var agentEnabledAnswer = true
        val gatePrefs = FakeSharedPreferences()
            .seed(SettingsRepository.KEY_VOICE_ENABLED, true)
        val gateRepository = mockk<SettingsRepository>().also { repository ->
            coEvery { repository.isAgentEnabled() } answers { agentEnabledAnswer }
        }
        val gateSettings = AssistantSettings(gatePrefs, gateRepository)
        private val prewarmContext = mockk<Context> {
            every { checkSelfPermission(Manifest.permission.READ_CONTACTS) } answers {
                if (contactsPermissionGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            }
            every { checkPermission(Manifest.permission.READ_CONTACTS, any(), any()) } answers {
                if (contactsPermissionGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            }
        }

        val prewarmer = ContactsPrewarmer(
            prewarmContext,
            gateSettings,
            pbap,
            vendor,
            CoroutineScope(SupervisorJob() + dispatcher),
        )
    }

    @Test
    fun `session start prewarms both layers once while they stay fresh`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("fresh caches are not refetched on a second session", 1, f.queries.get())
        assertEquals(1, f.attempts.get())
    }

    @Test
    fun `session start does nothing when no phone is connected`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.connected = false
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(0, f.queries.get())
        assertEquals(0, f.attempts.get())
    }

    @Test
    fun `acl connect prewarms after the thirty second delay and not before`() = runTest {
        assertEquals(30_000L, AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(29_999L)
        runCurrent()
        assertEquals("no prewarm before the delay elapses", 0, f.queries.get())
        assertEquals(0, f.attempts.get())
        testScheduler.advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())
    }

    @Test
    fun `prewarm fires again after both caches pass their ttl`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.vendorNow += VendorContactsSource.CACHE_TTL_MS + 1
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(2, f.queries.get())
        assertEquals(2, f.attempts.get())
    }

    // Only the vendor cache expired: the prewarm still runs, the vendor layer refetches,
    // and the PBAP layer answers from its own fresh cache without a socket attempt.
    @Test
    fun `prewarm with only the vendor cache expired refetches vendor only`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.vendorNow += VendorContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(2, f.queries.get())
        assertEquals("pbap cache still fresh, no socket attempt", 1, f.attempts.get())
    }

    @Test
    fun `acl disconnect cancels the pending delayed prewarm and drops the vendor cache`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertTrue(f.vendor.hasFreshCache())

        f.pbap.onAclDisconnected?.invoke()
        assertFalse("disconnect drops the vendor cache", f.vendor.hasFreshCache())

        // A fresh connect schedules a delayed prewarm; disconnecting before it fires
        // cancels it, so no fetch ever starts for that connect.
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(10_000L)
        f.pbap.onAclDisconnected?.invoke()
        testScheduler.advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertEquals("cancelled delayed prewarm never queried again", 1, f.queries.get())
    }

    // Real threads: the vendor fetch is blocked mid-query when the disconnect lands. The
    // prewarmer cancels its wait and clears the vendor cache, which cancels the app-scoped
    // fetch; its late result must not be committed, and the next load refetches. No settle
    // sleep is needed: clearCache drops the cache synchronously, and the next load either
    // joins the discarded flight's replacement or reads the refilled cache — either way it
    // returns only after a committed fetch, with exactly one refetch query.
    @Test(timeout = 60_000)
    fun `acl disconnect during the vendor fetch discards its result`() {
        val release = CountDownLatch(1)
        val f = Fixture(Dispatchers.Default, blockVendor = release)
        runBlocking {
            f.prewarmer.onSessionListening()
            assertTrue("vendor fetch started", f.vendorStarted.await(5, TimeUnit.SECONDS))
            f.pbap.onAclDisconnected?.invoke()
            assertFalse("disconnect dropped the vendor cache synchronously", f.vendor.hasFreshCache())
            release.countDown()
            val outcome = f.vendor.load()
            assertTrue(outcome is ContactsLayerOutcome.Loaded)
            assertEquals("next load refetched exactly once after the discard", 2, f.queries.get())
        }
    }

    // D1.5 single-flight meets the review follow-up: overlapping session triggers share the
    // one in-flight prewarm, but the ACL connect in between drops the vendor cache
    // synchronously, which cancels that blocked in-flight fetch (a lookup awaiting it would
    // see the cancelled outcome as loading-like — pinned in CompositeContactsProviderTest).
    // The next load therefore refetches exactly once instead of joining the discarded
    // flight; the delayed connect prewarm is cancelled by the closing disconnect.
    @Test(timeout = 60_000)
    fun `overlapping triggers share one prewarm until an acl connect cancels the in-flight vendor fetch`() {
        val release = CountDownLatch(1)
        val f = Fixture(Dispatchers.Default, blockVendor = release)
        runBlocking {
            f.prewarmer.onSessionListening()
            assertTrue("first prewarm fetch started", f.vendorStarted.await(5, TimeUnit.SECONDS))
            f.prewarmer.onSessionListening()
            // Model the production receiver, which clears the PBAP cache before notifying.
            f.pbap.clearCache()
            f.pbap.onAclConnected?.invoke()
            assertFalse("acl connect dropped the vendor cache synchronously", f.vendor.hasFreshCache())
            release.countDown()
            // load() returns only after a committed fetch, so the query count is settled:
            // the cancelled flight queried once, the refetch queried once more.
            assertTrue(f.vendor.load() is ContactsLayerOutcome.Loaded)
            assertEquals("connect cancelled the in-flight fetch and the next load refetched once", 2, f.queries.get())
            f.pbap.onAclDisconnected?.invoke()
        }
    }

    // Review follow-up on the ACL path: a reconnect drops the vendor cache synchronously
    // (the head unit may resync its phonebook), so the delayed prewarm refetches the vendor
    // layer even though its cache was still fresh. The fixture models the production
    // receiver explicitly: PbapContactsSource's BroadcastReceiver clears the PBAP cache
    // before notifying the prewarmer, so the test calls pbap.clearCache() itself before
    // invoking the callback — both layers are dropped, and the delayed prewarm refetches
    // both, exactly as a real reconnect behaves.
    @Test
    fun `acl reconnect clears both caches and refetches both layers after the delay`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())
        assertTrue(f.vendor.hasFreshCache())
        assertTrue(f.pbap.hasFreshCache())

        f.pbap.clearCache()
        f.pbap.onAclConnected?.invoke()
        assertFalse("acl connect drops the vendor cache synchronously", f.vendor.hasFreshCache())
        assertFalse("receiver cleared the pbap cache before notifying", f.pbap.hasFreshCache())
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("vendor refetched after the connect cleared it", 2, f.queries.get())
        assertEquals("pbap refetched after the receiver cleared it", 2, f.attempts.get())
    }

    // Review follow-up gate: without READ_CONTACTS neither trigger may touch a source —
    // every provider read would only fail. The session trigger answers at once; the ACL
    // trigger is gated when its delayed prewarm fires.
    @Test
    fun `no prewarm on either trigger when the contacts permission is denied`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.contactsPermissionGranted = false

        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(0, f.queries.get())
        assertEquals(0, f.attempts.get())

        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("gated-off ACL prewarm never queried vendor", 0, f.queries.get())
        assertEquals("gated-off ACL prewarm never attempted PBAP", 0, f.attempts.get())
    }

    // Review follow-up gate: with the voice master switch off the assistant cannot run a
    // voice session, so neither trigger prewarms contacts no session can use.
    @Test
    fun `no prewarm on either trigger when the voice switch is off`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.gatePrefs.seed(SettingsRepository.KEY_VOICE_ENABLED, false)

        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(0, f.queries.get())
        assertEquals(0, f.attempts.get())

        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("gated-off ACL prewarm never queried vendor", 0, f.queries.get())
        assertEquals("gated-off ACL prewarm never attempted PBAP", 0, f.attempts.get())
    }

    // Review follow-up gate: agent off with the default (offline) voice language disables
    // the engine itself, so neither trigger prewarms. The non-offline exception — agent off
    // still allowed — is pinned in ContactsPrewarmGateTest.
    @Test
    fun `no prewarm on either trigger when the agent is off for the offline voice language`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.agentEnabledAnswer = false

        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(0, f.queries.get())
        assertEquals(0, f.attempts.get())

        f.pbap.clearCache()
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("gated-off ACL prewarm never queried vendor", 0, f.queries.get())
        assertEquals("gated-off ACL prewarm never attempted PBAP", 0, f.attempts.get())
    }

    // Review follow-up gate, allowed branch at the trigger level: agent off does not
    // disable the assistant for a non-offline voice language (PL), so both triggers still
    // prewarm — the session trigger at once and the ACL trigger after its delay (the
    // reconnect first drops both caches foreground, hence the second fetch round).
    @Test
    fun `both triggers prewarm with the agent off for a non-offline voice language`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.agentEnabledAnswer = false
        f.gatePrefs.seed(VoiceLanguage.PREF_KEY, VoiceLanguage.PL.code)

        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.pbap.clearCache()
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("delayed ACL prewarm still fires for the online language", 2, f.queries.get())
        assertEquals(2, f.attempts.get())
    }

    // Delayed-path fresh-cache suppression: the connect clears both caches and schedules
    // the delayed prewarm, but a session trigger inside the delay window refills them, so
    // when the delayed job fires both caches are fresh again and it must not fetch.
    @Test
    fun `delayed acl prewarm is suppressed when a session trigger refilled both caches during the delay`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.pbap.clearCache()
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(10_000L)
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("session trigger refilled the vendor cache inside the delay window", 2, f.queries.get())
        assertEquals("session trigger refilled the pbap cache inside the delay window", 2, f.attempts.get())

        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS - 10_000L)
        advanceUntilIdle()
        assertEquals("delayed prewarm suppressed once both caches are fresh again", 2, f.queries.get())
        assertEquals(2, f.attempts.get())
    }
}
