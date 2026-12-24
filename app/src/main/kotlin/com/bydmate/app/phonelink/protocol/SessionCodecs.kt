@file:Suppress("TooManyFunctions") // one codec pair per session.* operation and push (LP.9, LP.10)

package com.bydmate.app.phonelink.protocol

import java.time.ZoneId

/** LP.7 capability state; [OTHER] is any value a later phone version sends that this car does not know. */
enum class CapabilityStatus(val wire: String?) {
    READY(ContractNames.STATE_READY),
    NEEDS_PERMISSION(ContractNames.STATE_NEEDS_PERMISSION),
    DISABLED(ContractNames.STATE_DISABLED),
    UNSUPPORTED(ContractNames.STATE_UNSUPPORTED),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value to a status, unknown values to [OTHER] (LP.6 Unknown content). */
        fun fromWire(raw: String): CapabilityStatus = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** LP.9 `session.closing.reason`; [OTHER] is any unknown value. */
enum class ClosingReason(val wire: String?) {
    REPLACED(ContractNames.CLOSING_REPLACED),
    UNPAIRED(ContractNames.CLOSING_UNPAIRED),
    SHUTDOWN(ContractNames.CLOSING_SHUTDOWN),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value to a reason, unknown values to [OTHER]. */
        fun fromWire(raw: String): ClosingReason = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** `session.hello` request body (LP.9). */
data class SessionHelloRequest(
    val carApp: String = ContractNames.CAR_APP_NAME,
    val carVersion: String,
    val protoMinor: Int = ContractNames.PROTO_MINOR,
    val carName: String? = null,
)

/** One capability entry of the `session.hello` / `session.status` response. */
data class CapabilityInfo(
    val version: Int,
    val state: CapabilityStatus,
    val missing: List<String> = emptyList(),
)

/** `setup` of the `session.hello` / `session.status` response. */
data class SetupFlags(val autoStart: Boolean, val notificationAccess: Boolean)

/** The `session.hello` response and the `session.status` response (LP.9). */
data class SessionStatus(
    val phoneApp: String,
    val phoneVersion: String,
    val protoMinor: Int,
    val androidSdk: Int,
    val nowMs: Long,
    val tz: String,
    val capabilities: Map<String, CapabilityInfo>,
    val setup: SetupFlags,
    val device: String? = null,
) {
    /** LP.7: a capability the phone does not list counts as [CapabilityStatus.UNSUPPORTED]. */
    fun stateOf(name: String): CapabilityStatus = capabilities[name]?.state ?: CapabilityStatus.UNSUPPORTED

    /**
     * LP.7: whether capability [name] may be used. The car MUST use only operations of
     * capabilities in state `ready`; a car that knows version [minVersion] also works with a
     * phone that reports a higher version.
     */
    fun isReady(name: String, minVersion: Int = 1): Boolean {
        val info = capabilities[name] ?: return false
        return info.state == CapabilityStatus.READY && info.version >= minVersion
    }

    /**
     * The permission names to tell the user to allow on the phone for capability [name], or an
     * empty list when it isn't reporting `needs_permission` (LP.7).
     */
    fun missingPermissions(name: String): List<String> {
        val info = capabilities[name] ?: return emptyList()
        return if (info.state == CapabilityStatus.NEEDS_PERMISSION) info.missing else emptyList()
    }

    /**
     * Whether the phone's `proto_minor` is at least [minor]. Minor versions only add compatible
     * things (LP.7); check this before using a feature added in [minor].
     */
    fun supportsProtoMinor(minor: Int): Boolean = protoMinor >= minor
}

/** `session.ping` response body. */
data class SessionPingResponse(val nowMs: Long, val tz: String)

/** `session.settings` request body; values are keyed by LP.10 setting names. */
data class SessionSettingsRequest(val values: Map<String, JsonValue>)

/** `session.settings` response body. */
data class SessionSettingsResponse(val applied: List<String>, val ignored: List<String>)

/** Codecs for `session.*` operations and pushes (LP.9, LP.10). */
object SessionCodecs {

    /** Encodes `session.hello`; validates the string limits of LP.9. */
    fun encodeHelloRequest(request: SessionHelloRequest): JsonValue.Obj {
        requireMaxCodePoints(request.carApp, Limits.TEXT_DISPLAY_NAME_MAX, ContractNames.F_CAR_APP)
        requireMaxCodePoints(request.carVersion, Limits.TEXT_DISPLAY_NAME_MAX, ContractNames.F_CAR_VERSION)
        request.carName?.let { requireMaxCodePoints(it, Limits.TEXT_DISPLAY_NAME_MAX, ContractNames.F_CAR_NAME) }
        return jsonObject {
            put(ContractNames.F_CAR_APP, request.carApp)
            put(ContractNames.F_CAR_VERSION, request.carVersion)
            put(ContractNames.F_PROTO_MINOR, request.protoMinor)
            putIfPresent(ContractNames.F_CAR_NAME, request.carName)
        }
    }

    /** Decodes `session.hello` with the same limits. */
    fun decodeHelloRequest(obj: JsonValue.Obj): SessionHelloRequest {
        val request = SessionHelloRequest(
            carApp = obj.requireString(ContractNames.F_CAR_APP),
            carVersion = obj.requireString(ContractNames.F_CAR_VERSION),
            protoMinor = obj.requireInt(ContractNames.F_PROTO_MINOR),
            carName = obj.stringOrNull(ContractNames.F_CAR_NAME),
        )
        requireMaxCodePoints(request.carApp, Limits.TEXT_DISPLAY_NAME_MAX, ContractNames.F_CAR_APP)
        requireMaxCodePoints(request.carVersion, Limits.TEXT_DISPLAY_NAME_MAX, ContractNames.F_CAR_VERSION)
        request.carName?.let { requireMaxCodePoints(it, Limits.TEXT_DISPLAY_NAME_MAX, ContractNames.F_CAR_NAME) }
        return request
    }

    /** Encodes the shared `session.hello` / `session.status` response body. */
    fun encodeStatusResponse(status: SessionStatus): JsonValue.Obj = jsonObject {
        put(ContractNames.F_PHONE_APP, status.phoneApp)
        put(ContractNames.F_PHONE_VERSION, status.phoneVersion)
        put(ContractNames.F_PROTO_MINOR, status.protoMinor)
        put(ContractNames.F_ANDROID_SDK, status.androidSdk)
        put(ContractNames.F_NOW_MS, status.nowMs)
        put(ContractNames.F_TZ, status.tz)
        putIfPresent(ContractNames.F_DEVICE, status.device)
        putObject(ContractNames.F_CAPABILITIES) {
            for ((name, info) in status.capabilities) {
                putObject(name) {
                    put(ContractNames.F_VERSION, info.version)
                    put(ContractNames.F_STATE, requireWire(info.state.wire, ContractNames.F_STATE))
                    if (info.missing.isNotEmpty()) putStrings(ContractNames.F_MISSING, info.missing)
                }
            }
        }
        putObject(ContractNames.F_SETUP) {
            put(ContractNames.F_AUTO_START, status.setup.autoStart)
            put(ContractNames.F_NOTIFICATION_ACCESS, status.setup.notificationAccess)
        }
    }

    /**
     * Decodes the shared `session.hello` / `session.status` response body.
     *
     * Labels (`phone_app`, `phone_version`, `device`) are truncated to
     * [Limits.TEXT_DISPLAY_NAME_MAX] code points like other display labels (LP.4). A `tz` that is
     * not an IANA id within [Limits.TEXT_TZ_MAX] falls back to `UTC` ([decodeTz]) so a bad value
     * from the phone does not fail the session or later requests.
     */
    fun decodeStatusResponse(obj: JsonValue.Obj): SessionStatus = SessionStatus(
        phoneApp = LinkText.truncateCodePoints(
            obj.requireString(ContractNames.F_PHONE_APP),
            Limits.TEXT_DISPLAY_NAME_MAX,
        ),
        phoneVersion = LinkText.truncateCodePoints(
            obj.requireString(ContractNames.F_PHONE_VERSION),
            Limits.TEXT_DISPLAY_NAME_MAX,
        ),
        protoMinor = obj.requireInt(ContractNames.F_PROTO_MINOR),
        androidSdk = obj.requireInt(ContractNames.F_ANDROID_SDK),
        nowMs = obj.requireLong(ContractNames.F_NOW_MS),
        tz = decodeTz(obj),
        device = obj.stringOrNull(ContractNames.F_DEVICE)
            ?.let { LinkText.truncateCodePoints(it, Limits.TEXT_DISPLAY_NAME_MAX) },
        capabilities = decodeCapabilities(obj.requireObject(ContractNames.F_CAPABILITIES)),
        setup = decodeSetup(obj.requireObject(ContractNames.F_SETUP)),
    )

    /**
     * Decodes the capability map; an entry whose name is longer than [Limits.CAPABILITY_NAME_MAX]
     * cannot be a contract capability and is ignored (LP.7: an unlisted capability counts as
     * `unsupported`).
     */
    private fun decodeCapabilities(obj: JsonValue.Obj): Map<String, CapabilityInfo> {
        val result = LinkedHashMap<String, CapabilityInfo>()
        for ((name, value) in obj.fields) {
            val entry = value as? JsonValue.Obj
                ?: throw ContractFieldException(ContractNames.F_CAPABILITIES, "capability entry must be an object")
            if (LinkText.codePointLength(name) > Limits.CAPABILITY_NAME_MAX) continue
            result[name] = decodeCapabilityInfo(entry)
        }
        return result
    }

    private fun decodeCapabilityInfo(obj: JsonValue.Obj): CapabilityInfo = CapabilityInfo(
        version = obj.requireInt(ContractNames.F_VERSION),
        state = CapabilityStatus.fromWire(obj.requireString(ContractNames.F_STATE)),
        missing = (obj.stringListOrNull(ContractNames.F_MISSING) ?: emptyList()).map {
            LinkText.truncateCodePoints(it, Limits.TEXT_DISPLAY_NAME_MAX)
        },
    )

    private fun decodeSetup(obj: JsonValue.Obj): SetupFlags = SetupFlags(
        autoStart = obj.requireBool(ContractNames.F_AUTO_START),
        notificationAccess = obj.requireBool(ContractNames.F_NOTIFICATION_ACCESS),
    )

    /** The empty `{}` request body of `session.status`, `session.ping`, `session.unpair` and `{}` responses. */
    fun encodeEmptyBody(): JsonValue.Obj = JsonValue.Obj(emptyMap())

    /** Returns [obj] unchanged: the body is empty in version 1 and unknown fields are ignored (LP.6). */
    fun decodeEmptyBody(obj: JsonValue.Obj): JsonValue.Obj = obj

    /** Encodes `session.ping` response. */
    fun encodePingResponse(response: SessionPingResponse): JsonValue.Obj = jsonObject {
        put(ContractNames.F_NOW_MS, response.nowMs)
        put(ContractNames.F_TZ, response.tz)
    }

    /** Decodes `session.ping` response; an invalid `tz` falls back to `UTC` as in [decodeStatusResponse]. */
    fun decodePingResponse(obj: JsonValue.Obj): SessionPingResponse = SessionPingResponse(
        nowMs = obj.requireLong(ContractNames.F_NOW_MS),
        tz = decodeTz(obj),
    )

    /**
     * LP.8: time zones are IANA ids. A peer `tz` outside the IANA id set or longer than
     * [Limits.TEXT_TZ_MAX] is replaced by [ContractNames.TZ_UTC], so later car requests stay
     * valid and the session keeps working (LP.7: unknown values must not break processing).
     */
    private fun decodeTz(obj: JsonValue.Obj): String {
        val raw = obj.requireString(ContractNames.F_TZ)
        if (raw.length > Limits.TEXT_TZ_MAX || raw !in ZoneId.getAvailableZoneIds()) {
            return ContractNames.TZ_UTC
        }
        return raw
    }

    /** Encodes `session.settings` request. */
    fun encodeSettingsRequest(request: SessionSettingsRequest): JsonValue.Obj = jsonObject {
        putObject(ContractNames.F_VALUES) {
            for ((key, value) in request.values) put(key, value)
        }
    }

    /** Decodes `session.settings` request. */
    fun decodeSettingsRequest(obj: JsonValue.Obj): SessionSettingsRequest {
        val values = obj.requireObject(ContractNames.F_VALUES)
        return SessionSettingsRequest(LinkedHashMap(values.fields))
    }

    /** Encodes `session.settings` response. */
    fun encodeSettingsResponse(response: SessionSettingsResponse): JsonValue.Obj = jsonObject {
        putStrings(ContractNames.F_APPLIED, response.applied)
        putStrings(ContractNames.F_IGNORED, response.ignored)
    }

    /** Decodes `session.settings` response. */
    fun decodeSettingsResponse(obj: JsonValue.Obj): SessionSettingsResponse = SessionSettingsResponse(
        applied = obj.requireStringList(ContractNames.F_APPLIED),
        ignored = obj.requireStringList(ContractNames.F_IGNORED),
    )

    /** Encodes the `session.closing` push body. */
    fun encodeClosingPush(reason: ClosingReason): JsonValue.Obj = jsonObject {
        put(ContractNames.F_REASON, requireWire(reason.wire, ContractNames.F_REASON))
    }

    /** Decodes the `session.closing` push body. */
    fun decodeClosingPush(obj: JsonValue.Obj): ClosingReason =
        ClosingReason.fromWire(obj.requireString(ContractNames.F_REASON))
}
