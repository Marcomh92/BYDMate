package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkCrypto
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.StrictJson
import com.bydmate.app.phonelink.protocol.boolOrNull
import com.bydmate.app.phonelink.protocol.intOrNull
import com.bydmate.app.phonelink.protocol.jsonObject
import com.bydmate.app.phonelink.protocol.longOrNull
import com.bydmate.app.phonelink.protocol.objectOrNull
import com.bydmate.app.phonelink.protocol.stringListOrNull
import com.bydmate.app.phonelink.protocol.stringOrNull

/** Capability state as the phone reported it (LP.7); a capability missing from the list is [UNSUPPORTED]. */
enum class LinkCapabilityStatus(val wire: String) {
    READY("ready"),
    NEEDS_PERMISSION("needs_permission"),
    DISABLED("disabled"),
    UNSUPPORTED("unsupported"),
    OTHER("other"),
    ;

    companion object {
        /** The status named [raw], or [OTHER] for a value this car doesn't know. */
        fun fromWire(raw: String?): LinkCapabilityStatus = entries.firstOrNull { it.wire == raw } ?: OTHER
    }
}

/** One capability entry of the last `session.hello` or `session.status` response. */
data class LinkCapability(
    val version: Int,
    val state: LinkCapabilityStatus,
    val missing: List<String> = emptyList(),
)

/** The phone's `setup` flags from the last `session.hello` or `session.status`. */
data class LinkSetup(val autoStart: Boolean, val notificationAccess: Boolean)

/**
 * The phone's last reported state, persisted across sessions to decide tool availability (AV-22).
 *
 * A capability missing from [capabilities] counts as [LinkCapabilityStatus.UNSUPPORTED] (LP.7).
 * [permissions] derives the phone's permission flags from that state: `notification_access`
 * from the setup flag, `calendar`/`contacts`/`sms`/`call_log`/`phone_state`/`answer_calls` from
 * the matching capability being [LinkCapabilityStatus.READY].
 */
data class LinkCapabilities(
    val phoneName: String? = null,
    val phoneVersion: String? = null,
    val protoMinor: Int = 0,
    val updatedAtMs: Long = 0L,
    val capabilities: Map<String, LinkCapability> = emptyMap(),
    val setup: LinkSetup? = null,
    val permissions: Map<String, Boolean> = emptyMap(),
    /** True when the phone reported none of the seven known capabilities (an old phone app). */
    val oldPhone: Boolean = false,
) {
    /** Whether any phone state was ever recorded. */
    val hasState: Boolean get() = updatedAtMs != 0L

    /** The entry for [capability], or null when the phone didn't list it. */
    fun capability(capability: String): LinkCapability? = capabilities[capability]

    /** The state of [capability]; missing from the list counts as [LinkCapabilityStatus.UNSUPPORTED]. */
    fun stateOf(capability: String): LinkCapabilityStatus = capabilities[capability]?.state ?: LinkCapabilityStatus.UNSUPPORTED

    /** Whether [capability] is in state `ready` at version [minVersion] or higher (LP.7). */
    fun isReady(capability: String, minVersion: Int = 1): Boolean {
        val info = capabilities[capability] ?: return false
        return info.state == LinkCapabilityStatus.READY && info.version >= minVersion
    }

    /** Whether the phone needs permissions for [capability]; empty when it doesn't report `needs_permission`. */
    fun missingPermissions(capability: String): List<String> {
        val info = capabilities[capability] ?: return emptyList()
        return if (info.state == LinkCapabilityStatus.NEEDS_PERMISSION) info.missing else emptyList()
    }

    /** Whether the phone granted [permission] in its last report (see the class comment for the derivation). */
    fun permissionGranted(permission: String): Boolean = permissions[permission] == true

    /** Whether `setup.auto_start` was true in the last report; true before the first report. */
    val autoStart: Boolean get() = setup?.autoStart ?: true

    /** The capability names this car knows at contract v1.0. */
    companion object {
        val KNOWN_CAPABILITIES: List<String> = listOf(
            ContractNames.CAP_MESSAGES,
            ContractNames.CAP_SMS,
            ContractNames.CAP_CONTACTS,
            ContractNames.CAP_CALENDAR,
            ContractNames.CAP_CALLS,
            ContractNames.CAP_CALL_LOG,
            ContractNames.CAP_CALL_CONTROL,
        )

        /** No phone state recorded yet. */
        fun empty(): LinkCapabilities = LinkCapabilities()
    }
}

/**
 * Persists the phone's reported capabilities in the `voice` preferences (keys `link_caps` and
 * `link_permissions` behind [AssistantSettings]) so tool availability survives app restarts
 * (AV-22).
 */
class LinkCapabilitiesStore(private val settings: AssistantSettings, private val wallClock: () -> Long = System::currentTimeMillis) {

    /** Reads the persisted snapshot; empty when nothing valid is stored. */
    fun load(): LinkCapabilities {
        val capabilities = LinkCapabilitiesJson.decode(settings.linkCapabilities())
        val permissions = LinkCapabilitiesJson.decodePermissions(settings.linkPermissions())
        return capabilities.copy(permissions = permissions)
    }

    /** Persists [status] from `session.hello` or `session.status` and returns the stored snapshot. */
    fun apply(status: SessionStatus, phoneName: String?, nowMs: Long = wallClock()): LinkCapabilities {
        val snapshot = LinkCapabilitiesJson.fromStatus(status, phoneName, nowMs)
        settings.setLinkCapabilities(LinkCapabilitiesJson.encode(snapshot))
        settings.setLinkPermissions(LinkCapabilitiesJson.encodePermissions(snapshot.permissions))
        return snapshot
    }

    /** Drops the persisted capabilities and permissions (on unpairing). */
    fun clear() {
        settings.setLinkCapabilities("")
        settings.setLinkPermissions("")
    }
}

/** JSON shape of the persisted capability snapshot; internal to the link storage. */
internal object LinkCapabilitiesJson {

    private const val F_VERSION = "v"
    private const val F_PHONE_NAME = "phone_name"
    private const val F_PHONE_VERSION = "phone_version"
    private const val F_PROTO_MINOR = "proto_minor"
    private const val F_UPDATED_MS = "updated_ms"
    private const val F_OLD_PHONE = "old_phone"
    private const val F_SETUP = "setup"
    private const val F_AUTO_START = "auto_start"
    private const val F_NOTIFICATION_ACCESS = "notification_access"
    private const val F_CAPABILITIES = "capabilities"
    private const val F_CAP_VERSION = "version"
    private const val F_CAP_STATE = "state"
    private const val F_CAP_MISSING = "missing"
    private const val FORMAT_VERSION = 1

    fun fromStatus(status: SessionStatus, phoneName: String?, nowMs: Long): LinkCapabilities {
        val capabilities = status.capabilities.mapValues { (_, info) ->
            LinkCapability(
                version = info.version,
                state = info.state.toLinkStatus(),
                missing = info.missing,
            )
        }
        val known = LinkCapabilities.KNOWN_CAPABILITIES.any { it in capabilities }
        val setup = LinkSetup(status.setup.autoStart, status.setup.notificationAccess)
        return LinkCapabilities(
            phoneName = phoneName,
            phoneVersion = status.phoneVersion,
            protoMinor = status.protoMinor,
            updatedAtMs = nowMs,
            capabilities = capabilities,
            setup = setup,
            permissions = derivePermissions(capabilities, setup),
            oldPhone = !known,
        )
    }

    fun encode(value: LinkCapabilities): String = StrictJson.write(
        jsonObject {
            put(F_VERSION, FORMAT_VERSION)
            putIfPresent(F_PHONE_NAME, value.phoneName)
            putIfPresent(F_PHONE_VERSION, value.phoneVersion)
            put(F_PROTO_MINOR, value.protoMinor)
            put(F_UPDATED_MS, value.updatedAtMs)
            put(F_OLD_PHONE, value.oldPhone)
            value.setup?.let { setup ->
                putObject(F_SETUP) {
                    put(F_AUTO_START, setup.autoStart)
                    put(F_NOTIFICATION_ACCESS, setup.notificationAccess)
                }
            }
            putObject(F_CAPABILITIES) {
                value.capabilities.forEach { (name, info) ->
                    putObject(name) {
                        put(F_CAP_VERSION, info.version)
                        put(F_CAP_STATE, info.state.wire)
                        putStrings(F_CAP_MISSING, info.missing)
                    }
                }
            }
        },
    )

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // any malformed stored JSON is treated as "no state"
    fun decode(raw: String): LinkCapabilities {
        if (raw.isEmpty()) return LinkCapabilities.empty()
        return try {
            parse(StrictJson.parseObject(raw))
        } catch (e: Exception) {
            LinkCapabilities.empty()
        }
    }

    fun encodePermissions(permissions: Map<String, Boolean>): String = StrictJson.write(
        jsonObject { permissions.forEach { (name, granted) -> put(name, granted) } },
    )

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // any malformed stored JSON is treated as "no permissions"
    fun decodePermissions(raw: String): Map<String, Boolean> {
        if (raw.isEmpty()) return emptyMap()
        return try {
            StrictJson.parseObject(raw).fields.mapNotNull { (name, value) ->
                val bool = (value as? JsonValue.Bool)?.value ?: return@mapNotNull null
                name to bool
            }.toMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun parse(obj: JsonValue.Obj): LinkCapabilities {
        val setupObj = obj.objectOrNull(F_SETUP)
        val setup = setupObj?.let {
            LinkSetup(
                autoStart = it.boolOrNull(F_AUTO_START) ?: return@let null,
                notificationAccess = it.boolOrNull(F_NOTIFICATION_ACCESS) ?: return@let null,
            )
        }
        val capsObj = obj.objectOrNull(F_CAPABILITIES) ?: return LinkCapabilities.empty()
        val capabilities = capsObj.fields.mapNotNull { (name, value) ->
            val entry = value as? JsonValue.Obj ?: return@mapNotNull null
            val version = entry.intOrNull(F_CAP_VERSION) ?: return@mapNotNull null
            val state = LinkCapabilityStatus.fromWire(entry.stringOrNull(F_CAP_STATE))
            val missing = entry.stringListOrNull(F_CAP_MISSING) ?: emptyList()
            name to LinkCapability(version, state, missing)
        }.toMap()
        return LinkCapabilities(
            phoneName = obj.stringOrNull(F_PHONE_NAME),
            phoneVersion = obj.stringOrNull(F_PHONE_VERSION),
            protoMinor = obj.intOrNull(F_PROTO_MINOR) ?: 0,
            updatedAtMs = obj.longOrNull(F_UPDATED_MS) ?: 0L,
            capabilities = capabilities,
            setup = setup,
            permissions = emptyMap(),
            oldPhone = obj.boolOrNull(F_OLD_PHONE) ?: false,
        )
    }

    private fun derivePermissions(capabilities: Map<String, LinkCapability>, setup: LinkSetup): Map<String, Boolean> {
        fun ready(name: String): Boolean = capabilities[name]?.let { it.state == LinkCapabilityStatus.READY && it.version >= 1 } ?: false
        return mapOf(
            ContractNames.PERM_NOTIFICATION_ACCESS to setup.notificationAccess,
            ContractNames.PERM_CALENDAR to ready(ContractNames.CAP_CALENDAR),
            ContractNames.PERM_CONTACTS to ready(ContractNames.CAP_CONTACTS),
            ContractNames.PERM_SMS to ready(ContractNames.CAP_SMS),
            ContractNames.PERM_CALL_LOG to ready(ContractNames.CAP_CALL_LOG),
            ContractNames.PERM_PHONE_STATE to ready(ContractNames.CAP_CALLS),
            ContractNames.PERM_ANSWER_CALLS to ready(ContractNames.CAP_CALL_CONTROL),
        )
    }

    private fun CapabilityStatus.toLinkStatus(): LinkCapabilityStatus = when (this) {
        CapabilityStatus.READY -> LinkCapabilityStatus.READY
        CapabilityStatus.NEEDS_PERMISSION -> LinkCapabilityStatus.NEEDS_PERMISSION
        CapabilityStatus.DISABLED -> LinkCapabilityStatus.DISABLED
        CapabilityStatus.UNSUPPORTED -> LinkCapabilityStatus.UNSUPPORTED
        CapabilityStatus.OTHER -> LinkCapabilityStatus.OTHER
    }
}

/** Wipes byte arrays in place (used for decrypted pairing keys and session keys). */
internal fun wipeBytes(vararg arrays: ByteArray?) {
    for (array in arrays) {
        if (array != null) LinkCrypto.wipe(array)
    }
}
