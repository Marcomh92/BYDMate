package com.bydmate.app.assistant.services

import android.content.Context
import android.util.Log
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
 * assistant that cannot read contacts or is switched off never warms them. Triggers:
 * - a voice session starting to listen while a phone is connected and the caches are absent or
 *   expired (or absent from the vendor side);
 * - [AssistantBudgets.PBAP_PREWARM_DELAY_MS] after a Bluetooth ACL connect, leaving the head
 *   unit's own phonebook sync room first.
 *
 * The constructor hooks the ACL callbacks on [PbapContactsSource], so the prewarmer (and with it
 * the source and its receiver) must be created eagerly at app start. An ACL connect drops the
 * vendor cache synchronously before the delayed prewarm is scheduled, and an ACL disconnect
 * cancels the pending and running prewarm and drops the vendor cache; the PBAP source already
 * dropped its own cache and cancelled its own fetch on the same ACL change.
 */
@Singleton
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

    init {
        pbap.onAclConnected = { onConnected() }
        pbap.onAclDisconnected = { onDisconnected() }
    }

    /**
     * Starts a prewarm when an assistant voice session begins listening, provided the assistant
     * may prewarm contacts, a phone is connected and a cache is absent or expired; otherwise
     * does nothing.
     */
    fun onSessionListening() {
        scope.launch { prewarmIfNeeded() }
    }

    private suspend fun prewarmIfNeeded() {
        if (!contactsPrewarmAllowed(context, settings)) return
        if (!pbap.isPhoneConnected()) return
        if (pbap.hasFreshCache() && vendor.hasFreshCache()) return
        startPrewarm()
    }

    /**
     * Drops the vendor snapshot synchronously on an ACL connect — the head unit may resync its
     * phonebook — then schedules the delayed prewarm; the PBAP source already dropped its own
     * cache on the same broadcast.
     */
    private fun onConnected() {
        vendor.clearCache()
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
            if (prewarmJob?.isActive == true) return
            prewarmJob = scope.launch { runPrewarm() }
        }
    }

    private suspend fun runPrewarm() {
        coroutineScope {
            launch { prewarmLayer("pbap") { pbap.load() } }
            launch { prewarmLayer("vendor") { vendor.load() } }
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
            delayedJob = null
            prewarmJob = null
        }
        vendor.clearCache()
    }

    private companion object {
        const val TAG = "ContactsPrewarmer"
    }
}
