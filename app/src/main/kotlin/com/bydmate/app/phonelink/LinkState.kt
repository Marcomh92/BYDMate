package com.bydmate.app.phonelink

/** Why the link stopped connecting on its own (plan sections 4.3.2 and 4.3.3). */
enum class LinkErrorReason(val wire: String) {
    /** The phone no longer knows this car (`unknown_peer` / `bad_proof`); the driver must pair again. */
    PAIR_AGAIN("pair_again"),

    /** The phone app is too old or refused the protocol version; it must be updated. */
    UPDATE_PHONE_APP("update_phone_app"),

    /** The Android Keystore cannot generate or use the pairing-key key. */
    KEYSTORE_UNAVAILABLE("keystore_unavailable"),
}

/** Connection state of the phone link: shown in Settings and used for tool availability (AV-22). */
sealed interface LinkState {
    /** No phone is paired. */
    data object Unpaired : LinkState

    /** Paired, not connected; the manager retries per the LP.11 schedule. */
    data object Disconnected : LinkState

    /** Paired, opening a connection, handshaking or waiting for the `session.hello` response. */
    data object Connecting : LinkState

    /** A session is established; [capabilities] is the phone's last reported state. */
    data class Connected(val phoneName: String?, val capabilities: LinkCapabilities) : LinkState

    /** Paired, but automatic connecting stopped for [reason]. */
    data class Error(val reason: LinkErrorReason) : LinkState
}

/** Whether a session is established. */
val LinkState.isConnected: Boolean get() = this is LinkState.Connected
