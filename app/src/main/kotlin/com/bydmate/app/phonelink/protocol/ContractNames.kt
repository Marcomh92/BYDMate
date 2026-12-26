package com.bydmate.app.phonelink.protocol

/**
 * Every string the BYDMate Link Protocol v1.1 puts on the wire, defined once.
 *
 * The reference is Appendix C of the assistant v3 plan (LP.1–LP.14). Codecs, state machines and
 * the head-unit transport refer to these constants instead of repeating literals, so a contract
 * audit (LP.13) has one place to check. This object holds the whole wire vocabulary: JSON field
 * names (`F_*`), message types, kinds, error codes, reasons, operations, pushes, capabilities,
 * permission names, settings keys, enumerations and crypto labels. Numeric bounds and timers are
 * in [Limits].
 */
object ContractNames {
    /** Contract version this implementation speaks; sent as the string in the README (LP.13). */
    const val CONTRACT_VERSION = "1.1"

    /** Protocol major version carried as `proto` in `pair_start` and `auth_hello` (LP.7). */
    const val PROTO_MAJOR = 1

    /** Protocol minor version carried as `proto_minor` in `session.hello` (LP.7). */
    const val PROTO_MINOR = 1

    /** First `messages` capability version with the `media` object and `messages.media` (LP.7). */
    const val MESSAGES_MEDIA_VERSION = 2

    /** `car_app` of the head-unit app. */
    const val CAR_APP_NAME = "BYDMate"

    /** `phone_app` of the phone app; also the RFCOMM service name (LP.2). */
    const val PHONE_APP_NAME = "BYDMate Link"

    /** RFCOMM service UUID of T1 (LP.2). */
    const val RFCOMM_SERVICE_UUID = "e994f3a6-cef3-4bbd-aff6-c0da9a08b8b8"

    // LP.4 / LP.5 plain-frame message types (`t`).
    const val T_PAIR_START = "pair_start"
    const val T_PAIR_COMMIT = "pair_commit"
    const val T_PAIR_REFUSED = "pair_refused"
    const val T_PAIR_KEY = "pair_key"
    const val T_PAIR_REVEAL = "pair_reveal"
    const val T_PAIR_CONFIRM = "pair_confirm"
    const val T_PAIR_ABORT = "pair_abort"
    const val T_AUTH_HELLO = "auth_hello"
    const val T_AUTH_CHALLENGE = "auth_challenge"
    const val T_AUTH_PROOF = "auth_proof"
    const val T_AUTH_OK = "auth_ok"
    const val T_AUTH_FAIL = "auth_fail"

    // Shared reasons.
    const val REASON_VERSION = "version"
    const val REASON_PROTOCOL_ERROR = "protocol_error"
    const val REASON_TIMEOUT = "timeout"

    // LP.4 `pair_refused` reasons.
    const val REASON_NOT_IN_PAIRING_MODE = "not_in_pairing_mode"

    // LP.4 `pair_abort` reasons.
    const val REASON_COMMIT_MISMATCH = "commit_mismatch"
    const val REASON_INVALID_KEY = "invalid_key"
    const val REASON_USER_REJECTED = "user_rejected"
    const val REASON_BAD_CONFIRM = "bad_confirm"

    // LP.5 `auth_fail` reasons.
    const val REASON_UNKNOWN_PEER = "unknown_peer"
    const val REASON_BAD_PROOF = "bad_proof"

    // LP.6 envelope kinds.
    const val KIND_REQUEST = "request"
    const val KIND_RESPONSE = "response"
    const val KIND_ERROR = "error"
    const val KIND_PUSH = "push"

    // LP.6 error codes.
    const val ERROR_BAD_REQUEST = "bad_request"
    const val ERROR_UNKNOWN_OP = "unknown_op"
    const val ERROR_UNAVAILABLE = "unavailable"
    const val ERROR_PERMISSION_MISSING = "permission_missing"
    const val ERROR_NOT_FOUND = "not_found"
    const val ERROR_NOT_ALLOWED = "not_allowed"
    const val ERROR_BUSY = "busy"
    const val ERROR_FAILED = "failed"
    const val ERROR_OUTCOME_UNKNOWN = "outcome_unknown"
    const val ERROR_INTERNAL = "internal"

    // LP.6 / LP.9 error detail reasons.
    const val REASON_NO_REPLY_ACTION = "no_reply_action"
    const val REASON_LINK_REJECTED = "link_rejected"
    const val REASON_RATE_LIMITED = "rate_limited"
    const val REASON_NO_MARK_READ_ACTION = "no_mark_read_action"
    const val REASON_NO_SIM = "no_sim"
    const val REASON_RADIO_OFF = "radio_off"
    const val REASON_RADIO_ERROR = "radio_error"
    const val REASON_READ_ONLY_CALENDAR = "read_only_calendar"
    const val REASON_NOT_ORGANIZER = "not_organizer"
    const val REASON_HAS_ATTENDEES = "has_attendees"
    const val REASON_SERIES_NOT_SYNCED = "series_not_synced"
    const val REASON_SERIES_HAS_EXCEPTIONS = "series_has_exceptions"
    const val REASON_SERIES_HAS_RDATE = "series_has_rdate"
    const val REASON_CALENDAR_NOT_SYNCED = "calendar_not_synced"
    const val REASON_MEDIA_PENDING = "media_pending"
    const val REASON_MEDIA_TOO_LARGE = "media_too_large"
    const val REASON_MEDIA_UNREADABLE = "media_unreadable"

    // LP.7 capability names.
    const val CAP_MESSAGES = "messages"
    const val CAP_SMS = "sms"
    const val CAP_CONTACTS = "contacts"
    const val CAP_CALENDAR = "calendar"
    const val CAP_CALLS = "calls"
    const val CAP_CALL_LOG = "call_log"
    const val CAP_CALL_CONTROL = "call_control"

    // LP.7 capability states.
    const val STATE_READY = "ready"
    const val STATE_NEEDS_PERMISSION = "needs_permission"
    const val STATE_DISABLED = "disabled"
    const val STATE_UNSUPPORTED = "unsupported"

    // LP.7 permission names.
    const val PERM_NOTIFICATION_ACCESS = "notification_access"
    const val PERM_CALENDAR = "calendar"
    const val PERM_CONTACTS = "contacts"
    const val PERM_SMS = "sms"
    const val PERM_CALL_LOG = "call_log"
    const val PERM_PHONE_STATE = "phone_state"
    const val PERM_ANSWER_CALLS = "answer_calls"

    /** Only in `detail.missing` of a `messages.media` error (LP.7). */
    const val PERM_VOICE_NOTES = "voice_notes"

    // LP.9 operations.
    const val OP_SESSION_HELLO = "session.hello"
    const val OP_SESSION_STATUS = "session.status"
    const val OP_SESSION_PING = "session.ping"
    const val OP_SESSION_SETTINGS = "session.settings"
    const val OP_SESSION_UNPAIR = "session.unpair"
    const val OP_MESSAGES_ACTIVE = "messages.active"
    const val OP_MESSAGES_REPLY = "messages.reply"
    const val OP_MESSAGES_MARK_READ = "messages.mark_read"
    const val OP_MESSAGES_ROUTES = "messages.routes"
    const val OP_MESSAGES_APPS = "messages.apps"
    const val OP_MESSAGES_MEDIA = "messages.media"
    const val OP_SMS_SEND = "sms.send"
    const val OP_CONTACTS_LOOKUP = "contacts.lookup"
    const val OP_CALENDAR_CALENDARS = "calendar.calendars"
    const val OP_CALENDAR_EVENTS = "calendar.events"
    const val OP_CALENDAR_EVENT = "calendar.event"
    const val OP_CALENDAR_CREATE = "calendar.create"
    const val OP_CALENDAR_UPDATE = "calendar.update"
    const val OP_CALENDAR_DELETE = "calendar.delete"
    const val OP_CALL_LOG_QUERY = "call_log.query"
    const val OP_CALL_CONTROL_ANSWER = "call_control.answer"
    const val OP_CALL_CONTROL_DECLINE = "call_control.decline"
    const val OP_CALL_CONTROL_HANGUP = "call_control.hangup"

    // LP.9 pushes.
    const val PUSH_MESSAGES_POSTED = "messages.posted"
    const val PUSH_MESSAGES_REMOVED = "messages.removed"
    const val PUSH_CALENDAR_CHANGED = "calendar.changed"
    const val PUSH_CALLS_STATE = "calls.state"
    const val PUSH_CALLS_MISSED = "calls.missed"
    const val PUSH_SESSION_CHANGED = "session.changed"
    const val PUSH_SESSION_CLOSING = "session.closing"

    // LP.10 settings keys.
    const val SETTING_MESSAGES_APPS = "messages.apps"
    const val SETTING_MESSAGES_SAVED_LINKS = "messages.saved_links"
    const val SETTING_MESSAGES_SAVED_LINK_DAYS = "messages.saved_link_days"

    // LP.9 enumeration values.
    const val EVENT_STATUS_CONFIRMED = "confirmed"
    const val EVENT_STATUS_TENTATIVE = "tentative"
    const val EVENT_STATUS_CANCELLED = "cancelled"
    const val SELF_STATUS_ORGANIZER = "organizer"
    const val SELF_STATUS_ACCEPTED = "accepted"
    const val SELF_STATUS_TENTATIVE = "tentative"
    const val SELF_STATUS_DECLINED = "declined"
    const val SELF_STATUS_INVITED = "invited"
    const val SELF_STATUS_NONE = "none"
    const val ATTENDEE_STATUS_ACCEPTED = "accepted"
    const val ATTENDEE_STATUS_TENTATIVE = "tentative"
    const val ATTENDEE_STATUS_DECLINED = "declined"
    const val ATTENDEE_STATUS_INVITED = "invited"
    const val ATTENDEE_STATUS_NONE = "none"
    const val AVAILABILITY_BUSY = "busy"
    const val AVAILABILITY_FREE = "free"
    const val AVAILABILITY_TENTATIVE = "tentative"
    const val ITEM_KIND_EVENT = "event"
    const val ITEM_KIND_REMINDER = "reminder"
    const val SCOPE_THIS = "this"
    const val SCOPE_ALL = "all"
    const val CLEAR_LOCATION = "location"
    const val CLEAR_ALERT_MIN = "alert_min"
    const val CLEAR_DESCRIPTION = "description"
    const val REMOVED_READ = "read"
    const val REMOVED_DISMISSED = "dismissed"
    const val REMOVED_REPLIED = "replied"
    const val REMOVED_OTHER = "other"
    const val CLOSING_REPLACED = "replaced"
    const val CLOSING_UNPAIRED = "unpaired"
    const val CLOSING_SHUTDOWN = "shutdown"
    const val CALL_STATE_IDLE = "idle"
    const val CALL_STATE_RINGING = "ringing"
    const val CALL_STATE_OFFHOOK = "offhook"
    const val CALL_TYPE_MISSED = "missed"
    const val CALL_TYPE_INCOMING = "incoming"
    const val CALL_TYPE_OUTGOING = "outgoing"
    const val CALL_TYPE_REJECTED = "rejected"
    const val ROUTE_KIND_ACTIVE = "active"
    const val ROUTE_KIND_SAVED = "saved"
    const val ROUTE_MATCH_NUMBER = "number"
    const val ROUTE_MATCH_NAME = "name"
    const val SEND_STATUS_SENT = "sent"
    const val SEND_STATUS_SUBMITTED = "submitted"
    const val MEDIA_KIND_IMAGE = "image"
    const val MEDIA_KIND_AUDIO = "audio"
    const val MEDIA_KIND_OTHER = "other"
    const val NUMBER_TYPE_MOBILE = "mobile"
    const val NUMBER_TYPE_HOME = "home"
    const val NUMBER_TYPE_WORK = "work"
    const val NUMBER_TYPE_OTHER = "other"
    const val REQUEST_TYPE_OTHER = "other"

    // LP.3-LP.10 JSON field names.
    const val F_ACCOUNT_NAME = "account_name"
    const val F_ACCOUNT_TYPE = "account_type"
    const val F_AGE_MIN = "age_min"
    const val F_ALERT_MIN = "alert_min"
    const val F_ALL_DAY = "all_day"
    const val F_ALLOWED = "allowed"
    const val F_ANDROID_SDK = "android_sdk"
    const val F_APP = "app"
    const val F_APP_LABEL = "app_label"
    const val F_APPLIED = "applied"
    const val F_APPS = "apps"
    const val F_ATTENDEE_COUNT = "attendee_count"
    const val F_ATTENDEES = "attendees"
    const val F_AUTO_START = "auto_start"
    const val F_AVAILABILITY = "availability"
    const val F_BEGIN_MS = "begin_ms"
    const val F_BODY = "body"
    const val F_CALENDAR_ID = "calendar_id"
    const val F_CALENDAR_IDS = "calendar_ids"
    const val F_CALENDARS = "calendars"
    const val F_CALL_ID = "call_id"
    const val F_CALLS = "calls"
    const val F_CAN_MARK_READ = "can_mark_read"
    const val F_CAN_REPLY = "can_reply"
    const val F_CAPABILITIES = "capabilities"
    const val F_CAR_APP = "car_app"
    const val F_CAR_ID = "car_id"
    const val F_CAR_NAME = "car_name"
    const val F_CAR_VERSION = "car_version"
    const val F_CLEAR = "clear"
    const val F_CODE = "code"
    const val F_COLOR = "color"
    const val F_COMMIT = "commit"
    const val F_CONTACT = "contact"
    const val F_CONTACT_ID = "contact_id"
    const val F_CONTACTS = "contacts"
    const val F_DATA = "data"
    const val F_DESCRIPTION = "description"
    const val F_DETAIL = "detail"
    const val F_DEVICE = "device"
    const val F_DURATION_MS = "duration_ms"
    const val F_DURATION_S = "duration_s"
    const val F_E164 = "e164"
    const val F_END_MS = "end_ms"
    const val F_ERROR = "error"
    const val F_EVENT = "event"
    const val F_EVENT_ID = "event_id"
    const val F_EVENTS = "events"
    const val F_FROM = "from"
    // `detail.field` of a `bad_request` error (LP.6).
    const val F_FIELD = "field"
    const val F_REPLAYED = "replayed"
    /** Fallback time zone for a peer `tz` that is missing from the IANA id set; a valid IANA id (LP.8). */
    const val TZ_UTC = "UTC"
    const val F_FROM_MS = "from_ms"
    const val F_GROUP = "group"
    const val F_HAS_NOTES = "has_notes"
    const val F_ID = "id"
    const val F_IGNORED = "ignored"
    const val F_INSTALLED = "installed"
    const val F_INSTANCE_BEGIN_MS = "instance_begin_ms"
    const val F_IS_NEW = "new"
    const val F_KIND = "kind"
    const val F_LIMIT = "limit"
    const val F_LOCATION = "location"
    const val F_MAC = "mac"
    const val F_MATCH = "match"
    const val F_MAX_AGE_MIN = "max_age_min"
    const val F_MAX_BYTES = "max_bytes"
    const val F_MEDIA = "media"
    const val F_MEDIA_ID = "media_id"
    const val F_MESSAGE = "message"
    const val F_MESSAGES = "messages"
    const val F_MIME = "mime"
    const val F_MISSING = "missing"
    const val F_NAME = "name"
    const val F_NONCE = "nonce"
    const val F_NOTES = "notes"
    const val F_NOTIFICATION_ACCESS = "notification_access"
    const val F_NOW_MS = "now_ms"
    const val F_NUMBER = "number"
    const val F_NUMBERS = "numbers"
    const val F_OFFSET = "offset"
    const val F_ONLINE = "online"
    const val F_OP = "op"
    const val F_OP_KEY = "op_key"
    const val F_ORGANIZER = "organizer"
    const val F_PARTS = "parts"
    const val F_PHONE_APP = "phone_app"
    const val F_PHONE_ID = "phone_id"
    const val F_PHONE_NAME = "phone_name"
    const val F_PHONE_VERSION = "phone_version"
    const val F_PK = "pk"
    const val F_PRIMARY = "primary"
    const val F_PROTO = "proto"
    const val F_PROTO_MINOR = "proto_minor"
    const val F_QUERY = "query"
    const val F_REASON = "reason"
    const val F_RECURRING = "recurring"
    const val F_RETRY_AFTER_MS = "retry_after_ms"
    const val F_ROUTES = "routes"
    const val F_RRULE = "rrule"
    const val F_SCOPE = "scope"
    const val F_SELF = "self"
    const val F_SELF_STATUS = "self_status"
    const val F_SENDER = "sender"
    const val F_SET = "set"
    const val F_SETUP = "setup"
    const val F_SINCE_MS = "since_ms"
    const val F_STATE = "state"
    const val F_STATUS = "status"
    const val F_T = "t"
    const val F_TEXT = "text"
    const val F_THREAD = "thread"
    const val F_THREAD_ID = "thread_id"
    const val F_THREADS = "threads"
    const val F_TITLE = "title"
    const val F_TO_MS = "to_ms"
    const val F_TOTAL_BYTES = "total_bytes"
    const val F_TRUNCATED = "truncated"
    const val F_TS_MS = "ts_ms"
    const val F_TYPE = "type"
    const val F_TYPES = "types"
    const val F_TZ = "tz"
    const val F_VALUES = "values"
    const val F_VERSION = "version"
    const val F_VISIBLE = "visible"
    const val F_WRITABLE = "writable"

    // LP.9 `calendar.create` rrule subset (RFC 5545 names, weekday codes and FREQ values).
    const val RRULE_PART_FREQ = "FREQ"
    const val RRULE_PART_INTERVAL = "INTERVAL"
    const val RRULE_PART_BYDAY = "BYDAY"
    const val RRULE_PART_BYMONTHDAY = "BYMONTHDAY"
    const val RRULE_PART_COUNT = "COUNT"
    const val RRULE_PART_UNTIL = "UNTIL"
    const val RRULE_FREQ_DAILY = "DAILY"
    const val RRULE_FREQ_WEEKLY = "WEEKLY"
    const val RRULE_FREQ_MONTHLY = "MONTHLY"
    const val RRULE_FREQ_YEARLY = "YEARLY"
    const val RRULE_BYDAY_MO = "MO"
    const val RRULE_BYDAY_TU = "TU"
    const val RRULE_BYDAY_WE = "WE"
    const val RRULE_BYDAY_TH = "TH"
    const val RRULE_BYDAY_FR = "FR"
    const val RRULE_BYDAY_SA = "SA"
    const val RRULE_BYDAY_SU = "SU"

    // LP.4 / LP.5 crypto labels (UTF-8, no terminator, no length prefix).
    const val LABEL_COMMIT = "BYDMateLink v1 commit"
    const val LABEL_TRANSCRIPT = "BYDMateLink v1 transcript"
    const val LABEL_SAS = "BYDMateLink v1 sas"
    const val LABEL_PAIRING_KEY = "BYDMateLink v1 pairing key"
    const val LABEL_CONFIRM = "BYDMateLink v1 confirm"
    const val LABEL_AUTH_PHONE = "BYDMateLink v1 auth phone"
    const val LABEL_AUTH_CAR = "BYDMateLink v1 auth car"
    const val LABEL_KEY_C2P = "BYDMateLink v1 key c2p"
    const val LABEL_KEY_P2C = "BYDMateLink v1 key p2c"

    // LP.10 default `messages.apps` allowlist.
    val DEFAULT_MESSAGE_APPS: List<String> = listOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "org.thoughtcrime.securesms",
        "org.telegram.messenger",
    )
}
