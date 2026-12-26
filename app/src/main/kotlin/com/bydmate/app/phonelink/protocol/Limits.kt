package com.bydmate.app.phonelink.protocol

/**
 * Every numeric bound, size limit and timer of the BYDMate Link Protocol v1.1.
 *
 * The reference is Appendix C (LP.3–LP.14). Timers are in milliseconds on the clock supplied by
 * the caller through each state machine's `nowMs` parameters and `onTick`/`onDeadline` calls
 * (`LinkClock` names such a source); sizes are in bytes unless the name says otherwise, and
 * character limits count Unicode code points (LP.3 Conventions).
 */
object Limits {
    // LP.3 framing.
    /** Smallest plain-frame body: one empty JSON object. */
    const val PLAIN_FRAME_MIN_BYTES = 2
    /** Largest plain-frame body. */
    const val PLAIN_FRAME_MAX_BYTES = 4096
    /** Smallest secure-frame body: one plaintext type byte plus the 16-byte GCM tag. */
    const val SECURE_FRAME_MIN_BYTES = 17
    /** Largest secure-frame body: 262,144 bytes of plaintext plus the 16-byte GCM tag. */
    const val SECURE_FRAME_MAX_BYTES = 262160
    /** Largest secure-frame plaintext, including its type byte. */
    const val MAX_SECURE_PLAINTEXT_BYTES = 262144
    /** AES-256-GCM tag length in bytes. */
    const val GCM_TAG_BYTES = 16
    /** GCM nonce length in bytes: `u32be dir ‖ u64be seq`. */
    const val NONCE_BYTES = 12
    /** Direction byte for car-to-phone frames in the nonce. */
    const val DIRECTION_CAR_TO_PHONE = 1
    /** Direction byte for phone-to-car frames in the nonce. */
    const val DIRECTION_PHONE_TO_CAR = 2
    /** Secure-frame plaintext type byte of a message frame. */
    const val PAYLOAD_TYPE_MESSAGE = 0x01
    // Every other plaintext type byte is reserved (LP.3).

    // LP.3 JSON.
    /** Maximum container nesting depth of a JSON document. */
    const val MAX_JSON_DEPTH = 16
    /** Largest magnitude of a JSON integer: 2^53 − 1. */
    const val JSON_INT_MAX = 9007199254740991L

    // LP.4 / LP.5 sizes.
    const val ID_BYTES = 16
    const val NONCE_BYTES_RAW = 32
    const val PUBLIC_KEY_BYTES = 65
    const val COMMIT_BYTES = 32
    const val MAC_BYTES = 32
    const val PAIRING_KEY_BYTES = 32
    const val SHARED_SECRET_BYTES = 32
    const val P256_FIELD_BYTES = 32
    const val P256_UNCOMPRESSED_PREFIX = 0x04

    // LP.4 SAS.
    const val SAS_MODULUS = 1_000_000
    const val SAS_GROUP_SIZE = 1_000

    // LP.6 envelope.
    const val ENVELOPE_ID_MIN = 1L
    const val ENVELOPE_ID_MAX = 2_147_483_647L
    const val MAX_OUTSTANDING_REQUESTS = 8
    const val FRAME_WRITE_STALL_MS = 10_000L
    /**
     * Longest envelope `op` name accepted (LP.6 alphabet `[a-z0-9_.]`; the longest contract
     * operation is 20 characters). A longer `op` is an envelope violation, so peer text cannot be
     * retained in diagnostics without bound.
     */
    const val OP_NAME_MAX_CHARS = 64
    /** Longest `error.code` kept from a peer; a longer code is stored truncated to this many code points. */
    const val ERROR_CODE_MAX_CHARS = 64

    // LP.4 timers.
    const val PAIR_STEP_TIMEOUT_MS = 10_000L
    const val PAIR_USER_DECISION_TIMEOUT_MS = 60_000L
    const val PAIR_PEER_CONFIRM_TIMEOUT_MS = 70_000L
    /** Phone-side pairing-mode duration; recorded for orientation and the fake phone. */
    const val PAIRING_MODE_DURATION_MS = 120_000L

    // LP.5 timers.
    const val HANDSHAKE_TIMEOUT_MS = 5_000L
    const val FIRST_MESSAGE_TIMEOUT_MS = 5_000L

    // LP.9 / LP.11 request timing.
    const val REQUEST_GIVE_UP_GRACE_MS = 2_000L
    const val LIVENESS_IDLE_PING_MS = 30_000L
    const val LIVENESS_PING_CLOSE_MS = 10_000L

    // LP.9 per-operation deadlines (phone's deadline; the car waits deadline + 2 s).
    const val DEADLINE_SESSION_HELLO_MS = 5_000L
    const val DEADLINE_SESSION_STATUS_MS = 5_000L
    const val DEADLINE_SESSION_PING_MS = 2_000L
    const val DEADLINE_SESSION_SETTINGS_MS = 5_000L
    const val DEADLINE_SESSION_UNPAIR_MS = 5_000L
    const val DEADLINE_MESSAGES_ACTIVE_MS = 3_000L
    const val DEADLINE_MESSAGES_REPLY_MS = 8_000L
    const val DEADLINE_MESSAGES_MARK_READ_MS = 3_000L
    const val DEADLINE_MESSAGES_ROUTES_MS = 3_000L
    const val DEADLINE_MESSAGES_APPS_MS = 3_000L
    const val DEADLINE_MESSAGES_MEDIA_MS = 8_000L
    const val DEADLINE_SMS_SEND_MS = 20_000L
    const val DEADLINE_CONTACTS_LOOKUP_MS = 3_000L
    const val DEADLINE_CALENDAR_CALENDARS_MS = 3_000L
    const val DEADLINE_CALENDAR_EVENTS_MS = 6_000L
    const val DEADLINE_CALENDAR_EVENT_MS = 4_000L
    const val DEADLINE_CALENDAR_CREATE_MS = 8_000L
    const val DEADLINE_CALENDAR_UPDATE_MS = 8_000L
    const val DEADLINE_CALENDAR_DELETE_MS = 8_000L
    const val DEADLINE_CALL_LOG_QUERY_MS = 3_000L
    const val DEADLINE_CALL_CONTROL_MS = 3_000L

    // LP.8 / LP.9 string and list limits.
    const val TEXT_NAME_MAX = 80
    const val TEXT_CALENDAR_NAME_MAX = 80
    const val TEXT_APP_LABEL_MAX = 40
    const val TEXT_GROUP_TITLE_MAX = 120
    const val TEXT_EVENT_TITLE_MAX = 200
    const val TEXT_LOCATION_MAX = 300
    const val TEXT_DESCRIPTION_MAX = 2000
    const val TEXT_MESSAGE_MAX = 2000
    const val TEXT_MESSAGE_MIN = 1
    const val TEXT_EVENT_TITLE_MIN = 1
    const val TEXT_QUERY_MAX = 80
    const val TEXT_RRULE_MAX = 200
    /** `car_name`, `phone_name`, `car_app`, `phone_app`, versions, `device`. */
    const val TEXT_DISPLAY_NAME_MAX = 40
    /** Opaque ids: `thread_id`, `event_id`, `calendar_id`, `call_id`, `contact_id`. */
    const val TEXT_ID_MAX = 128
    /** `number` as the phone stores it. */
    const val TEXT_NUMBER_MAX = 40
    /** Time-zone id from the phone (the longest IANA id is 32 characters). */
    const val TEXT_TZ_MAX = 64
    /** Capability name in a `session.hello` / `session.status` response. */
    const val CAPABILITY_NAME_MAX = 64
    const val REQUEST_NUMBER_MAX_ENTRIES = 5
    const val CALENDAR_IDS_MAX = 50
    const val MESSAGE_APPS_LIST_MAX = 20
    const val ATTENDEE_MAX_COUNT = 10
    const val OP_KEY_MIN_LENGTH = 1
    const val OP_KEY_MAX_LENGTH = 64
    const val OP_KEY_RANDOM_BYTES = 16

    // LP.9 messages.media sizes.
    /** Most bytes one `messages.media` part carries; also the default `max_bytes`. */
    const val MEDIA_PART_MAX_BYTES = 131_072
    const val MEDIA_IMAGE_MAX_BYTES = 1_048_576
    const val MEDIA_AUDIO_MAX_BYTES = 4_194_304

    // LP.9 number rules.
    const val REQUEST_NUMBER_DIGITS_MIN = 3
    const val REQUEST_NUMBER_DIGITS_MAX = 20
    const val NUMBER_MATCH_MIN_DIGITS = 9
    const val NUMBER_MATCH_SUFFIX_DIGITS = 9

    // LP.9 parameter ranges and defaults.
    const val MESSAGES_ACTIVE_MAX_AGE_MIN_DEFAULT = 15
    const val MESSAGES_ACTIVE_MAX_AGE_MIN_MIN = 1
    const val MESSAGES_ACTIVE_MAX_AGE_MIN_MAX = 1440
    const val CONTACTS_LOOKUP_LIMIT_DEFAULT = 5
    const val CONTACTS_LOOKUP_LIMIT_MIN = 1
    const val CONTACTS_LOOKUP_LIMIT_MAX = 10
    const val CALENDAR_EVENTS_LIMIT_DEFAULT = 50
    const val CALENDAR_EVENTS_LIMIT_MIN = 1
    const val CALENDAR_EVENTS_LIMIT_MAX = 200
    const val CALL_LOG_LIMIT_DEFAULT = 20
    const val CALL_LOG_LIMIT_MIN = 1
    const val CALL_LOG_LIMIT_MAX = 50
    const val CALENDAR_WINDOW_MAX_DAYS = 31
    const val MILLIS_PER_DAY = 86_400_000L
    const val CALENDAR_WINDOW_MAX_MS = CALENDAR_WINDOW_MAX_DAYS * MILLIS_PER_DAY
    const val ALERT_MIN_MIN = 0
    const val ALERT_MIN_MAX = 40320
    const val RRULE_INTERVAL_MIN = 1
    const val RRULE_INTERVAL_MAX = 99
    const val RRULE_COUNT_MIN = 1
    const val RRULE_COUNT_MAX = 999
    const val RRULE_BYMONTHDAY_MIN = 1
    const val RRULE_BYMONTHDAY_MAX = 31

    // LP.10 settings.
    const val SAVED_LINK_DAYS_MIN = 1
    const val SAVED_LINK_DAYS_MAX = 30
    const val SAVED_LINK_DAYS_DEFAULT = 7
    const val SAVED_LINKS_DEFAULT = true

    // LP.9 write limits.
    const val WRITE_LIMIT_MESSAGES_REPLY_COUNT = 20
    const val WRITE_LIMIT_SMS_SEND_COUNT = 10
    const val WRITE_LIMIT_WINDOW_MS = 600_000L

    /** The deadline of [op] in LP.9, or null when [op] is not an LP.9 operation. */
    fun operationDeadlineMs(op: String): Long? = Operation.fromWire(op)?.deadlineMs
}
