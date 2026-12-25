package com.bydmate.app.assistant.core

import android.content.SharedPreferences
import com.bydmate.app.assistant.ports.PhoneContentEvictionPort
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The phone capabilities the driver can switch off (D-1). */
enum class PhoneContentKind {
    /** Phone calendar (events, reminders in the phone calendar, leave-by). */
    CALENDAR,

    /** Phone messages (strips, chime, auto-read, backlog, `<context unread>`). */
    MESSAGES,

    /** Phone calls (announcements, missed-call strips, call events and caller details). */
    CALLS,
}

/**
 * Whether each phone content kind may be used right now (D-1): the driver's phone-use switch
 * combined with the capability's own enabled switch.
 */
data class PhoneContentPermissions(
    val calendar: Boolean = true,
    val messages: Boolean = true,
    val calls: Boolean = true,
) {
    /** True when [kind] may be used. */
    fun allows(kind: PhoneContentKind): Boolean = when (kind) {
        PhoneContentKind.CALENDAR -> calendar
        PhoneContentKind.MESSAGES -> messages
        PhoneContentKind.CALLS -> calls
    }
}

/**
 * The single D-1 off-switch policy: may phone calendar, messages or calls be used now?
 *
 * The permissions are `link_use_calendar` for calendar, `link_use_messages && messages_enabled`
 * for messages and `link_use_calls` for calls. The object listens to the `voice` preferences, so
 * a setting change published by [AssistantSettings] is observed at once: every kind that turns
 * from on to off is cleared synchronously through [PhoneContentEvictionPort] before the new
 * [permissions] are emitted. Switching a kind back on only publishes the new permissions.
 *
 * Consumers read [allows] or collect [permissions]; [CapabilityAvailabilityResolver] is the one
 * composition point that intersects these permissions with the persisted link capabilities.
 */
@Singleton
class PhoneContentAccess @Inject constructor(
    private val settings: AssistantSettings,
    private val eviction: PhoneContentEvictionPort,
) {
    private val _permissions = MutableStateFlow(settings.phoneContentPermissions())

    /** Current permissions; updates on every change of the off-switch settings. */
    val permissions: StateFlow<PhoneContentPermissions> = _permissions.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in WATCHED_KEYS) refresh()
    }

    init {
        settings.registerPhoneContentListener(listener)
    }

    /** True when [kind] may be used right now. */
    fun allows(kind: PhoneContentKind): Boolean = _permissions.value.allows(kind)

    @Synchronized
    private fun refresh() {
        val next = settings.phoneContentPermissions()
        val previous = _permissions.value
        if (next == previous) return
        val revoked = PhoneContentKind.entries.filter { previous.allows(it) && !next.allows(it) }
        for (kind in revoked) {
            eviction.clear(kind)
        }
        if (revoked.isNotEmpty()) {
            if (PhoneContentKind.entries.none { next.allows(it) }) {
                PhoneContentPolicy.clearSensitivePhrases()
            } else {
                revoked.forEach { kind -> PhoneContentPolicy.clearSensitivePhrases(kind) }
            }
        }
        _permissions.value = next
    }

    private companion object {
        /** The preferences whose change alters a permission (D-1). */
        val WATCHED_KEYS = setOf(
            AssistantSettings.KEY_LINK_USE_CALENDAR,
            AssistantSettings.KEY_LINK_USE_MESSAGES,
            AssistantSettings.KEY_LINK_USE_CALLS,
            AssistantSettings.KEY_MESSAGES_ENABLED,
        )
    }
}
