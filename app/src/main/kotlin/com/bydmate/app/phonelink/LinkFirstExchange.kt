package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.phonelink.protocol.ContractFieldException
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkSettings
import com.bydmate.app.phonelink.protocol.MessagesActiveRequest
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionSettingsRequest
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.SettingsCodec
import com.bydmate.app.phonelink.protocol.StrictJson
import com.bydmate.app.phonelink.protocol.jsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs the first exchange of every session in the order of plan section 4.3.2:
 *
 * 1. `session.hello` (done by the protocol client before this runs);
 * 2. `session.settings`, when the car's capture settings changed since the last session;
 * 3. `messages.active`, with `max_age_min` = `messages_backlog_min` (a value of 0 skips the call);
 *    then, with messages ready and allowed, [LinkPushBus.messagesReady] is published;
 * 4. `calendar.calendars` + `calendar.events`, to fill [LinkCalendarCache];
 * 5. `calls.state` arrives on its own.
 *
 * Runs are serialized on [client.connectedStatus]; a failed step is traced and the next step
 * still runs. With [phoneContent] off for a kind, its steps are skipped: no `messages.active`
 * when messages are off (D-1, SET-01) and no calendar refresh when calendar is off (SET-02).
 *
 * A new or removed pairing clears the state kept outside [pairingStore] that belongs to the old
 * phone: capabilities, cached link content and the calendar choices (plan LNK-5, IOP-01).
 */
@Suppress("LongParameterList", "SwallowedException") // collaborators plus contract failures mapped to fixed trace codes
class LinkFirstExchange internal constructor(
    private val backend: LinkBackend,
    private val client: LinkClient,
    private val settings: AssistantSettings,
    private val pairingStore: LinkPairingStore,
    private val pushBus: LinkPushBus,
    private val calendarCache: LinkCalendarCache,
    private val trace: LinkTrace,
    private val scope: CoroutineScope,
    private val phoneContent: PhoneContentAccess? = null,
) {
    private val mutex = Mutex()
    private val startLock = Any()
    private var started = false

    init {
        pairingStore.addPairingChangedListener(::onPairingChanged)
        start()
    }

    /**
     * Drops everything that belonged to the previous pairing (plan LNK-5, IOP-01): the
     * capabilities and permissions the phone reported, the calendar choices the driver made for
     * its calendars, and the cached link content. A reinstalled or different phone therefore
     * starts from its defaults and receives the car's capture settings again.
     */
    private fun onPairingChanged() {
        settings.setLinkCapabilities("")
        settings.setLinkPermissions("")
        settings.setCalendarVisibleIds(emptySet())
        settings.setCalendarDetailLevels(emptyMap())
        settings.setCalendarWriteId(null)
        settings.setCalendarReminderId(null)
        calendarCache.clearLinkContent()
    }

    /**
     * Starts collecting `session.hello` statuses; idempotent.
     *
     * Hilt providers are lazy: the app entry point calls this so the first exchange runs from
     * app start, without waiting for Settings to be opened.
     */
    fun start() {
        synchronized(startLock) {
            if (started) return
            started = true
        }
        scope.launch {
            client.connectedStatus.collect { status -> mutex.withLock { run(status) } }
        }
    }

    internal suspend fun run(status: SessionStatus) {
        pushCaptureSettingsIfChanged()
        fetchBacklog(status)
        if (status.isReady(ContractNames.CAP_MESSAGES) && allows(PhoneContentKind.MESSAGES)) {
            pushBus.publishMessagesReady()
        }
        if (status.isReady(ContractNames.CAP_CALENDAR) && allows(PhoneContentKind.CALENDAR)) {
            calendarCache.refresh()
        }
    }

    /** True when [kind] may be used; without an injected policy every kind is allowed. */
    private fun allows(kind: PhoneContentKind): Boolean = phoneContent?.allows(kind) ?: true

    /**
     * Pushes the current capture settings (`messages.apps`, `messages.saved_links` and
     * `messages.saved_link_days`) while the phone link is connected. No-op when not connected
     * or when the phone already acknowledged the canonical settings.
     */
    fun requestCaptureSettingsPush() {
        if (client.state.value !is LinkState.Connected) return
        scope.launch {
            mutex.withLock {
                if (client.state.value is LinkState.Connected) pushCaptureSettingsIfChanged()
            }
        }
    }

    private suspend fun pushCaptureSettingsIfChanged() {
        val desired = LinkSettings(
            messagesApps = settings.messagesApps().toList(),
            messagesSavedLinks = settings.messagesSavedLinks(),
            messagesSavedLinkDays = settings.messagesLinkDays(),
        )
        val values = try {
            SettingsCodec.encodeValues(desired)
        } catch (e: ContractFieldException) {
            trace.record(Operation.SESSION_SETTINGS.wire, LinkTraceDirection.LOCAL, errorCode = "invalid_settings")
            return
        }
        val canonical = StrictJson.write(jsonObject { values.forEach { (key, value) -> put(key, value) } })
        if (pairingStore.captureSettings() == canonical) return
        val body = SessionCodecs.encodeSettingsRequest(SessionSettingsRequest(values))
        when (val outcome = backend.call(null, Operation.SESSION_SETTINGS, body, write = false)) {
            is BackendOutcome.Ok -> recordAppliedSettings(outcome.body, values)
            is BackendOutcome.Err -> trace.record(Operation.SESSION_SETTINGS.wire, LinkTraceDirection.IN, errorCode = outcome.failure.status.wire)
        }
    }

    /**
     * Records the snapshot of settings the phone actually applied: one it lists under `ignored`
     * is left out, so it isn't counted as applied and is offered again next time (plan LNK-5,
     * IOP-01).
     */
    private fun recordAppliedSettings(body: JsonValue.Obj, values: Map<String, JsonValue>) {
        val response = try {
            SessionCodecs.decodeSettingsResponse(body)
        } catch (e: ContractFieldException) {
            trace.record(Operation.SESSION_SETTINGS.wire, LinkTraceDirection.IN, errorCode = "bad_response")
            return
        }
        val ignored = response.ignored.toSet()
        val applied = StrictJson.write(jsonObject {
            values.forEach { (key, value) -> if (key !in ignored) put(key, value) }
        })
        pairingStore.setCaptureSettings(applied)
    }

    private suspend fun fetchBacklog(status: SessionStatus) {
        val backlogMinutes = settings.messagesBacklogMin()
        if (backlogMinutes <= 0 || !status.isReady(ContractNames.CAP_MESSAGES)) return
        if (!allows(PhoneContentKind.MESSAGES)) return
        val body = MessagesCodecs.encodeActiveRequest(MessagesActiveRequest(backlogMinutes))
        when (val outcome = backend.call(ContractNames.CAP_MESSAGES, Operation.MESSAGES_ACTIVE, body, write = false)) {
            is BackendOutcome.Err -> trace.record(Operation.MESSAGES_ACTIVE.wire, LinkTraceDirection.IN, errorCode = outcome.failure.status.wire)
            is BackendOutcome.Ok -> decodeBacklog(outcome.body)
        }
    }

    private fun decodeBacklog(body: JsonValue.Obj) {
        val threads = try {
            MessagesCodecs.decodeActiveResponse(body).threads.map { it.toPhone() }
        } catch (e: ContractFieldException) {
            trace.record(Operation.MESSAGES_ACTIVE.wire, LinkTraceDirection.IN, errorCode = "bad_response")
            return
        }
        pushBus.publishMessagesActive(threads)
    }
}
