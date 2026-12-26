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
import com.bydmate.app.agent.contacts.CompositeContactsProvider
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsLayerOutcome
import com.bydmate.app.agent.contacts.ContactsSearchResult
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
import org.robolectric.shadows.ShadowLog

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
 * BUG-038 item 4 latch coverage: a completed empty vendor load latches the vendor layer
 * absent while PBAP still prewarms, an ACL connect/disconnect clears the latch, a
 * non-empty load and a Failed/cancelled load do not latch, and a stale vendor result
 * from before an ACL epoch reset is ignored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ContactsPrewarmerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Real sources with counting/blocking seams; the mutable vars steer time and connectivity. */
    private inner class Fixture(
        dispatcher: CoroutineDispatcher,
        blockVendor: CountDownLatch? = null,
        gateVendorLoad: Boolean = false,
    ) {
        var vendorNow = 500_000L
        var pbapNow = 500_000L
        var connected = true
        var pbapDelivers = true
        var connectedProfile: Int? = null

        // Vendor latch seams (BUG-038 item 4): empty cursor yields a completed empty
        // vendor load; throwing CancellationException surfaces as a Failed outcome.
        // Defaults keep the one-row answer every pre-existing test relies on.
        var vendorReturnsEmpty = false
        var vendorThrowsCancellation = false

        // Counted on fetch threads, read on the test thread: atomic.
        val queries = AtomicInteger(0)
        val attempts = AtomicInteger(0)
        val vendorStarted = CountDownLatch(1)

        // Epoch-test seams: the gated mock vendor suspends load() on this gate.
        val vendorGate = CompletableDeferred<Unit>()
        val vendorLoadCalls = AtomicInteger(0)

        val vendorResolver = mockk<ContentResolver> {
            every { query(any<Uri>(), any(), any(), any(), any()) } answers {
                queries.incrementAndGet()
                vendorStarted.countDown()
                blockVendor?.await(10, TimeUnit.SECONDS)
                if (vendorThrowsCancellation) throw CancellationException("vendor read cancelled")
                MatrixCursor(arrayOf("display_name", "number")).apply {
                    if (!vendorReturnsEmpty) addRow(arrayOf("Anna de Vries", "+31612345678"))
                }
            }
        }

        val vendor: VendorContactsSource = if (gateVendorLoad) {
            gatedVendor()
        } else {
            VendorContactsSource(context, dispatcher).apply {
                contentResolver = vendorResolver
                packageManager = mockk<PackageManager>()
                authorityProvider = { listOf("vendor.flat") }
                nowMs = { vendorNow }
            }
        }

        // Gated mock vendor for the epoch test: load() suspends on [vendorGate], then
        // returns a completed empty result, so a test can reset the epoch (ACL connect)
        // while the stale read is still in flight and then release it. The relaxed
        // mock answers hasFreshCache() = false and clearCache() = Unit (absent cache).
        // Mocking the vendor here follows CompositeContactsProviderTest, which stubs
        // vendor.load() the same way; the real source cannot pause a Loaded result
        // across an ACL reset (a cancelled flight surfaces as Failed instead).
        private fun gatedVendor(): VendorContactsSource {
            val mock = mockk<VendorContactsSource>(relaxed = true)
            coEvery { mock.load(any()) } coAnswers {
                vendorLoadCalls.incrementAndGet()
                vendorGate.await()
                ContactsLayerOutcome.Loaded(emptyList())
            }
            return mock
        }

        private val device = mockk<BluetoothDevice> { every { address } returns "AA:00:00:00:00:01" }
        private val adapter = mockk<BluetoothAdapter> {
            every { isEnabled } returns true
            every { bondedDevices } returns setOf(device)
            every { cancelDiscovery() } returns true
            every { getRemoteDevice(any<String>()) } returns device
            every { getProfileConnectionState(any()) } answers {
                if (firstArg<Int>() == connectedProfile) {
                    BluetoothProfile.STATE_CONNECTED
                } else {
                    BluetoothProfile.STATE_DISCONNECTED
                }
            }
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
                    every { accessRefused } returns false
                    every { fetchPhonebook(any(), any()) } answers {
                        if (pbapDelivers) byteArrayOf(1, 2, 3) else null
                    }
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

    // Shared latch precondition: past both TTL windows a trigger must refetch only
    // PBAP (vendor queries stay 1, attempts reach 2). The hasFreshCache assertion
    // keeps the precondition discriminating — if the vendor failure TTL ever grows
    // past the advance below, the cache would still be fresh and the query count
    // would prove cache freshness, not the latch.
    private fun TestScope.triggerPastWindowsAssertVendorLatched(f: Fixture, latchedMessage: String) {
        f.vendorNow += VendorContactsSource.FAILURE_RETRY_MS + 1
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        assertFalse("vendor failure cache lapsed, latch is the only guard", f.vendor.hasFreshCache())
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(latchedMessage, 1, f.queries.get())
        assertEquals(2, f.attempts.get())
    }

    // The owner's case: the app starts while the phone is already connected, so no Bluetooth
    // event ever arrives; only the head unit's own audio profiles show the connection.
    @Test
    fun `app start with a connected phone, a voice session, and the first lookup finds the contact`() = runTest {
        // BluetoothProfile.A2DP_SINK (11) and HEADSET_CLIENT (16), hidden from the SDK.
        for (profile in listOf(11, 16)) {
            val f = Fixture(StandardTestDispatcher(testScheduler))
            f.connected = false // no ACL connect was seen
            f.connectedProfile = profile
            f.vendorReturnsEmpty = true

            f.prewarmer.onSessionListening()
            advanceUntilIdle()
            val lookupContext = mockk<Context> {
                every { checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
                every { checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
            }
            val provider = CompositeContactsProvider(
                lookupContext,
                mockk {
                    coEvery { searchWithDeadline(any(), any(), any(), any()) } returns
                        ContactsSearchResult.Matches(emptyList())
                },
                f.vendor,
                f.pbap,
                StandardTestDispatcher(testScheduler),
            ).also { it.nowMs = { testScheduler.currentTime } }

            val result = provider.searchWithDeadline("Anna", 8, false, Long.MAX_VALUE)

            val names = (result as ContactsSearchResult.Matches).contacts.map { it.name }
            assertEquals("profile $profile", listOf("Anna de Vries"), names)
            assertEquals("the lookup used the prewarmed phonebook", 1, f.attempts.get())
        }
    }

    // -- C-3: retry of a phonebook prewarm that delivered nothing --

    /** One failed phonebook fetch tries both PBAP service ids. */
    private fun Fixture.failedFetches() = attempts.get() / 2

    /** A fixture whose phone delivers nothing, after the first prewarm has failed. */
    private fun TestScope.failingFixture(): Fixture {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.pbapDelivers = false
        f.pbap.nowMs = { f.pbapNow + testScheduler.currentTime }
        f.prewarmer.onSessionListening()
        runCurrent()
        assertEquals(1, f.failedFetches())
        return f
    }

    private fun TestScope.advance(ms: Long) {
        testScheduler.advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `failed phonebook prewarm is retried after 31, 60, 120, 300 and 300 seconds, then given up`() = runTest {
        val f = failingFixture()
        var fetches = 1
        for (delayMs in listOf(31_000L, 60_000L, 120_000L, 300_000L, 300_000L)) {
            advance(delayMs - 1)
            assertEquals("before $delayMs", fetches, f.failedFetches())
            advance(1)
            assertEquals("at $delayMs", ++fetches, f.failedFetches())
        }

        advance(3_600_000L)

        assertEquals(6, f.failedFetches())
    }

    @Test
    fun `a retry that delivers the phonebook ends the schedule`() = runTest {
        val f = failingFixture()
        f.pbapDelivers = true
        advance(31_000L)
        val attempts = f.attempts.get()

        advance(3_600_000L)

        assertEquals(3, attempts)
        assertEquals(attempts, f.attempts.get())
    }

    @Test
    fun `retries end when the phone is gone or prewarming is no longer allowed`() = runTest {
        val changes = listOf<Pair<String, (Fixture) -> Unit>>(
            "acl disconnect" to { f -> f.pbap.onAclDisconnected?.invoke() },
            "phone not connected" to { f -> f.connected = false },
            "permission withdrawn" to { f -> f.contactsPermissionGranted = false },
            "voice switched off" to { f -> f.gatePrefs.seed(SettingsRepository.KEY_VOICE_ENABLED, false) },
        )
        for ((name, change) in changes) {
            val f = Fixture(StandardTestDispatcher(testScheduler))
            f.pbapDelivers = false
            val start = testScheduler.currentTime
            f.pbap.nowMs = { f.pbapNow + testScheduler.currentTime - start }
            f.prewarmer.onSessionListening()
            runCurrent()
            change(f)

            advance(3_600_000L)

            assertEquals(name, 1, f.failedFetches())
        }
    }

    @Test
    fun `a reconnect replaces the pending retry with a fresh warm-up and schedule`() = runTest {
        val f = failingFixture()
        advance(10_000L)
        f.pbap.onAclConnected?.invoke()

        advance(29_999L)
        assertEquals("the old retry at 31 s was cancelled", 1, f.failedFetches())
        advance(1)
        assertEquals("warm-up 30 s after the reconnect", 2, f.failedFetches())
        advance(31_000L)
        assertEquals("the schedule starts over", 3, f.failedFetches())
    }

    @Test
    fun `a session during a pending retry does not start a second schedule`() = runTest {
        val f = failingFixture()
        advance(30_001L)
        f.prewarmer.onSessionListening()
        runCurrent()
        assertEquals(2, f.failedFetches())

        advance(91_000L - 30_001L)

        assertEquals("only the first schedule's second retry", 3, f.failedFetches())
    }

    @Test
    fun `a failed refresh of an expired phonebook is retried too`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.pbap.nowMs = { f.pbapNow + testScheduler.currentTime }
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        f.pbapDelivers = false
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        runCurrent()
        val attempts = f.attempts.get()

        advance(31_000L)

        assertEquals(attempts + 2, f.attempts.get())
    }

    @Test
    fun `a withdrawn contacts permission drops the kept phonebook`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertTrue(f.pbap.hasFreshCache())
        f.contactsPermissionGranted = false

        f.prewarmer.onSessionListening()
        advanceUntilIdle()

        assertFalse(f.pbap.hasFreshCache())
    }

    @Test
    fun `each skipped prewarm logs its reason and nothing about contacts`() = runTest {
        val skips = listOf<Pair<String, (Fixture) -> Unit>>(
            "no_contacts_permission" to { f -> f.contactsPermissionGranted = false },
            "voice_off" to { f -> f.gatePrefs.seed(SettingsRepository.KEY_VOICE_ENABLED, false) },
            "assistant_off" to { f -> f.agentEnabledAnswer = false },
            "no_phone" to { f -> f.connected = false },
            "fresh_cache" to { f ->
                f.prewarmer.onSessionListening()
                advanceUntilIdle()
            },
            // A second trigger while the first one's prewarm has not finished.
            "already_running" to { f -> f.prewarmer.onSessionListening() },
        )
        for ((reason, arrange) in skips) {
            val f = Fixture(StandardTestDispatcher(testScheduler))
            ShadowLog.clear()
            arrange(f)

            f.prewarmer.onSessionListening()
            advanceUntilIdle()

            val lines = ShadowLog.getLogs().map { "${it.tag} ${it.msg}" }
            assertTrue("$reason missing in $lines", lines.any { it.endsWith("reason=$reason") })
            val content = listOf("Anna", "31612345678", "AA:00:00")
            assertTrue("$lines", lines.none { line -> content.any { it in line } })
        }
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

    // BUG-038 item 4: a completed empty vendor load latches the vendor layer absent at
    // the prewarmer, so triggers past the vendor failure window (30 s) do not re-query
    // it. PBAP is expired on a later trigger to prove a real prewarm still runs (and
    // still fetches PBAP) while the vendor query is skipped.
    @Test
    fun `empty vendor result latches absent so vendor queries once while pbap still prewarms`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.vendorReturnsEmpty = true
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        // Vendor failure cache lapses (>30 s) but PBAP is still fresh: latched vendor
        // counts as satisfied, so the trigger does not re-query vendor (nor PBAP).
        f.vendorNow += VendorContactsSource.FAILURE_RETRY_MS + 1
        assertFalse("vendor failure cache lapsed, latch is the only guard", f.vendor.hasFreshCache())
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("latched vendor not re-queried past its failure window", 1, f.queries.get())
        assertEquals("fresh PBAP cache, no new attempt", 1, f.attempts.get())

        // Expire PBAP too: a prewarm really starts and refetches PBAP, yet the latched
        // vendor layer is still not queried.
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("latched vendor skipped even when a prewarm runs", 1, f.queries.get())
        assertEquals("PBAP prewarm still runs while vendor is latched absent", 2, f.attempts.get())

        // A further trigger beyond another vendor window keeps the same counts.
        f.vendorNow += VendorContactsSource.FAILURE_RETRY_MS + 1
        assertFalse("vendor failure cache lapsed again", f.vendor.hasFreshCache())
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("repeated triggers still issue only one vendor load", 1, f.queries.get())
        assertEquals(3, f.attempts.get())
    }

    // BUG-038 item 4: the latch engages on the empty load, then an ACL connect clears
    // it (and drops both caches foreground, as in the reconnect test above), so the
    // delayed connect prewarm queries the vendor layer again.
    @Test
    fun `acl connect clears the vendor absent latch and the delayed prewarm re-queries vendor`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.vendorReturnsEmpty = true
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        triggerPastWindowsAssertVendorLatched(f, "vendor latched before the connect")

        f.pbap.clearCache()
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("connect cleared the latch, delayed prewarm re-queried vendor", 2, f.queries.get())
        assertEquals(3, f.attempts.get())
    }

    // BUG-038 item 4, disconnect path: disconnect clears the latch (and both caches),
    // so the next session trigger queries the vendor layer again.
    @Test
    fun `acl disconnect clears the vendor absent latch so the next trigger re-queries vendor`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.vendorReturnsEmpty = true
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        triggerPastWindowsAssertVendorLatched(f, "vendor latched before the disconnect")

        f.pbap.clearCache()
        f.pbap.onAclDisconnected?.invoke()
        // Callback invoked directly while the fixture still reports connected, so the
        // session trigger reaches the latch check; a real reconnect would also fire
        // the connect reset and mask the disconnect-path reset under test.
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("disconnect cleared the latch, next trigger re-queried vendor", 2, f.queries.get())
        assertEquals(3, f.attempts.get())
    }

    // BUG-038 item 4: after an ACL reset lets a vendor load through again, a non-empty
    // result does not latch the layer absent — once its success cache lapses, the next
    // trigger queries vendor again instead of treating it as satisfied forever.
    @Test
    fun `non-empty vendor load leaves latch cleared so vendor re-queries after cache ttl`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.vendorReturnsEmpty = true
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        triggerPastWindowsAssertVendorLatched(f, "vendor latched before the non-empty load")

        f.vendorReturnsEmpty = false
        f.pbap.clearCache()
        f.pbap.onAclConnected?.invoke()
        testScheduler.advanceTimeBy(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
        advanceUntilIdle()
        assertEquals("vendor re-queried after the connect reset", 2, f.queries.get())
        assertEquals(3, f.attempts.get())
        assertTrue("non-empty vendor result cached fresh", f.vendor.hasFreshCache())

        f.vendorNow += VendorContactsSource.CACHE_TTL_MS + 1
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("non-empty load did not latch, vendor re-queried past its TTL", 3, f.queries.get())
        assertEquals(4, f.attempts.get())
    }

    // BUG-038 item 4: a vendor load that ends Failed (here a CancellationException from
    // the provider, which the layer surfaces as Failed rather than a completed empty
    // result) must not latch. The next trigger past the PBAP window re-queries vendor.
    @Test
    fun `cancelled vendor load fails without latching so the next trigger re-queries vendor`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler))
        f.vendorThrowsCancellation = true
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals(1, f.queries.get())
        assertEquals(1, f.attempts.get())

        f.vendorNow += VendorContactsSource.FAILURE_RETRY_MS + 1
        assertFalse("failed vendor load wrote no fresh cache entry", f.vendor.hasFreshCache())
        f.pbapNow += PbapContactsSource.CACHE_TTL_MS + 1
        f.prewarmer.onSessionListening()
        advanceUntilIdle()
        assertEquals("failed vendor load did not latch, vendor re-queried", 2, f.queries.get())
        assertEquals(2, f.attempts.get())
    }

    // BUG-038 item 4 epoch guard: a vendor read that started before an ACL reset must
    // not apply its result to the latch afterwards. The gated mock vendor suspends
    // load() on a gate and then returns a completed empty result — the Loaded outcome
    // a fresh-cache hit racing the reset would produce (the real source surfaces a
    // cancelled flight as Failed instead, covered by the in-flight tests above). The
    // connect resets the epoch while the stale read is suspended; releasing it must
    // leave the latch cleared, so the delayed connect prewarm issues a second load.
    // If the epoch check were removed, the stale empty result would latch and the
    // delayed prewarm would skip vendor, leaving the load count at 1.
    @Test
    fun `stale vendor result from before an acl connect is ignored after the epoch reset`() = runTest {
        val f = Fixture(StandardTestDispatcher(testScheduler), gateVendorLoad = true)
        f.prewarmer.onSessionListening()
        runCurrent()
        assertEquals("first prewarm entered the gated vendor load", 1, f.vendorLoadCalls.get())
        assertEquals(1, f.attempts.get())

        f.pbap.clearCache()
        f.pbap.onAclConnected?.invoke()
        f.vendorGate.complete(Unit)
        advanceUntilIdle()
        assertEquals("stale result ignored, delayed prewarm re-queried vendor", 2, f.vendorLoadCalls.get())
        assertEquals("pbap refetched by the delayed prewarm", 2, f.attempts.get())
    }
}
