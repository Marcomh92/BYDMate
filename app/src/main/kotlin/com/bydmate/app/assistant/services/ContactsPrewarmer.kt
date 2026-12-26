package com.bydmate.app.assistant.services

import android.content.Context
import android.util.Log
import com.bydmate.app.agent.contacts.ContactsLayerOutcome
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.agent.contacts.VendorContactsSource
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Warms the Bluetooth and vendor phonebooks before the driver asks for a contact (D1.5).
 *
 * Nothing is persisted: the warmed contacts live only in the in-memory caches of
 * [PbapContactsSource] and [VendorContactsSource], and the fetches are those sources' app-scoped
 * single-flight jobs, so a prewarm and a concurrent lookup share one fetch and a caller stopping
 * its wait never cancels it. Both triggers first check
 * [contactsPrewarmAllowed] (`READ_CONTACTS` granted and the assistant enabled for voice), so an
 * assistant that cannot read contacts or is switched off never warms them; a missing permission
 * also drops the kept Bluetooth phonebook. Every skipped prewarm logs its reason. A PBAP
 * prewarm that delivers no phonebook is retried after [PBAP_RETRY_DELAYS_MS] while the phone
 * stays connected. Triggers:
 * - a voice session starting to listen while a phone is connected and the caches are absent or
 *   expired (or absent from the vendor side while the vendor layer is not latched absent);
 * - [AssistantBudgets.PBAP_PREWARM_DELAY_MS] after a Bluetooth ACL connect, leaving the head
 *   unit's own phonebook sync room first.
 *
 * The constructor hooks the ACL callbacks on [PbapContactsSource], so the prewarmer (and with it
 * the source and its receiver) must be created eagerly at app start. An ACL connect drops the
 * vendor cache and clears the vendor-absent latch synchronously before the delayed prewarm is
 * scheduled, and an ACL disconnect cancels the pending and running prewarm, drops the vendor
 * cache and clears the latch; the PBAP source decides for itself what the same ACL change means
 * for its phonebook and reports only the events that concern the phone, so another phone leaving
 * doesn't cancel a prewarm while one is still connected.
 *
 * A vendor layer whose completed read returned no contacts is latched absent: proactive
 * prewarming then skips the vendor fetch and treats the vendor layer as satisfied while still
 * prewarming PBAP, so a head unit without a vendor phonebook is not re-queried on every trigger
 * once [VendorContactsSource.FAILURE_RETRY_MS] lapses. Only a [ContactsLayerOutcome.Loaded]
 * outcome updates the latch — an empty list sets it, a non-empty list clears it — while
 * [ContactsLayerOutcome.Failed] (the shared fetch was cancelled by a cache clear or ACL change)
 * leaves it unchanged; the prewarm awaits `load()` without a deadline, so `Loading` is never
 * returned. Because the vendor layer is not queried while the latch is set, a set latch is in
 * practice cleared only by an ACL connect or disconnect; a non-empty load merely does not set
 * it. [VendorContactsSource] surfaces provider and discovery failures as an empty `Loaded`
 * result cached for [VendorContactsSource.FAILURE_RETRY_MS], so such a failure latches the
 * vendor layer absent as well; direct lookups still query the vendor source until the next ACL
 * change.
 */
@Singleton
@Suppress("TooManyFunctions") // triggers, retry and vendor latch stay with the singleton prewarmer
class ContactsPrewarmer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AssistantSettings,
    private val pbap: PbapContactsSource,
    private val vendor: VendorContactsSource,
    @Named("contacts") private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var delayedJob: Job? = null
    private var prewarmJob: Job? = null
    private var retryJob: Job? = null

    // Guarded by [lock]. [vendorAbsentLatched] records that the last completed vendor read
    // returned no contacts; [vendorEpoch] advances on every ACL change so a vendor read still
    // in flight across the change cannot apply its stale result to the latch.
    private var vendorAbsentLatched = false
    private var vendorEpoch = 0L

    init {
        pbap.onAclConnected = { onConnected() }
        pbap.onAclDisconnected = { onDisconnected() }
    }

    /**
     * Starts a prewarm when an assistant voice session begins listening, provided the assistant
     * may prewarm contacts, a phone is connected and a cache is absent or expired. A vendor
     * layer latched absent counts as satisfied, so only PBAP is prewarmed while the latch is
     * set; otherwise this does nothing.
     */
    fun onSessionListening() {
        scope.launch { prewarmIfNeeded() }
    }

    private suspend fun prewarmIfNeeded() {
        if (isBlocked()) return
        val vendorSatisfied = synchronized(lock) { vendorAbsentLatched || vendor.hasFreshCache() }
        if (pbap.hasFreshCache() && vendorSatisfied) {
            logSkip("fresh_cache")
            return
        }
        startPrewarm()
    }

    /** True, with the reason logged, when no phonebook may or can be read now. */
    private suspend fun isBlocked(): Boolean {
        val blocker = contactsPrewarmBlocker(context, settings)
            ?: "no_phone".takeUnless { pbap.isPhoneConnected() }
            ?: return false
        if (blocker == CONTACTS_PERMISSION_MISSING) pbap.clearCache()
        logSkip(blocker)
        return true
    }

    private fun logSkip(reason: String) {
        Log.i(TAG, "contacts prewarm skipped reason=$reason")
    }

    /**
     * Drops the vendor snapshot and clears the vendor-absent latch, advancing the epoch so an
     * in-flight vendor read cannot re-apply a stale result, synchronously on an ACL connect —
     * the head unit may resync its phonebook — then schedules the delayed prewarm; the PBAP
     * source has already applied the same broadcast to its phonebook.
     */
    private fun onConnected() {
        // Cache first, then epoch and latch, all under [lock]: a prewarm capturing the new
        // epoch must never observe the pre-change cache and re-latch its failure entry.
        synchronized(lock) {
            retryJob?.cancel()
            retryJob = null
            vendor.clearCache()
            vendorEpoch++
            vendorAbsentLatched = false
        }
        scheduleAfterConnect()
    }

    private fun scheduleAfterConnect() {
        synchronized(lock) {
            delayedJob?.cancel()
            delayedJob = scope.launch {
                delay(AssistantBudgets.PBAP_PREWARM_DELAY_MS)
                prewarmIfNeeded()
            }
        }
    }

    private fun startPrewarm() {
        synchronized(lock) {
            if (prewarmJob?.isActive == true) {
                logSkip("already_running")
                return
            }
            prewarmJob = scope.launch { runPrewarm() }
        }
    }

    private suspend fun runPrewarm() {
        coroutineScope {
            launch { if (!prewarmPbap()) scheduleRetry() }
            launch { prewarmVendorIfNeeded() }
        }
    }

    private suspend fun prewarmPbap(): Boolean {
        var delivered = false
        prewarmLayer("pbap") { delivered = pbap.prewarm() }
        return delivered
    }

    private fun scheduleRetry() {
        synchronized(lock) {
            if (retryJob?.isActive == true) return
            retryJob = scope.launch { retryPbap() }
        }
    }

    private suspend fun retryPbap() {
        for (delayMs in PBAP_RETRY_DELAYS_MS) {
            delay(delayMs)
            if (isBlocked() || prewarmPbap()) return
        }
        Log.i(TAG, "contacts prewarm pbap gave up after ${PBAP_RETRY_DELAYS_MS.size} retries")
    }

    private suspend fun prewarmVendorIfNeeded() {
        val epoch = synchronized(lock) {
            if (vendorAbsentLatched) return
            vendorEpoch
        }
        prewarmLayer("vendor") { refreshVendor(epoch) }
    }

    /**
     * Loads the vendor phonebook and reflects a [ContactsLayerOutcome.Loaded] outcome in the
     * absent latch: an empty list sets it and a non-empty list clears it. A
     * [ContactsLayerOutcome.Failed] outcome (the shared fetch was cancelled by a cache clear or
     * ACL change) leaves the latch unchanged, and a result from a read that crosses an ACL
     * change (epoch mismatch) is ignored. [VendorContactsSource] returns a provider or discovery
     * failure as an empty `Loaded` result, so such a failure sets the latch.
     */
    private suspend fun refreshVendor(epoch: Long) {
        val outcome = vendor.load()
        if (outcome !is ContactsLayerOutcome.Loaded) return
        synchronized(lock) {
            if (epoch != vendorEpoch) return
            vendorAbsentLatched = outcome.contacts.isEmpty()
        }
    }

    @Suppress("TooGenericExceptionCaught") // containment: a failing prewarm must never crash the app
    private suspend fun prewarmLayer(layer: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "contacts prewarm $layer failed: ${error.javaClass.simpleName}")
        }
    }

    private fun onDisconnected() {
        synchronized(lock) {
            delayedJob?.cancel()
            prewarmJob?.cancel()
            retryJob?.cancel()
            delayedJob = null
            prewarmJob = null
            retryJob = null
            // Cache first, then epoch and latch, matching [onConnected].
            vendor.clearCache()
            vendorEpoch++
            vendorAbsentLatched = false
        }
    }

    private companion object {
        const val TAG = "ContactsPrewarmer"

        // Each delay exceeds PbapContactsSource.FAILURE_RETRY_MS, so a retry reaches the phone.
        val PBAP_RETRY_DELAYS_MS = listOf(31_000L, 60_000L, 120_000L, 300_000L, 300_000L)
    }
}
