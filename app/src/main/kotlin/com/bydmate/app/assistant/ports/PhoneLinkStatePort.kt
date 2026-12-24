package com.bydmate.app.assistant.ports

import com.bydmate.app.phonelink.LinkState

/** Phone link state as `<context phone=…>` reports it (Section 4.10, item 4). */
enum class PhoneLinkStatus(val wire: String) {
    /** A paired phone is connected. */
    CONNECTED("connected"),

    /** A phone is paired but not connected. */
    OFF("off"),

    /** No phone is paired: the attribute is omitted from `<context>`. */
    UNPAIRED(""),
}

/**
 * Source of the phone link state for the context assembler. Production reads the live
 * `LinkClient.state` through [of] (`di.AssistantV3ContextModule`); the assembler defaults to
 * [None] (no phone paired).
 */
fun interface PhoneLinkStatePort {
    /** The current link state. */
    fun status(): PhoneLinkStatus

    companion object {
        /** No phone paired. */
        val None: PhoneLinkStatePort = PhoneLinkStatePort { PhoneLinkStatus.UNPAIRED }

        /**
         * Maps a [LinkState] snapshot onto the context status: `Connected` → `CONNECTED`; any
         * other paired state (`Disconnected`, `Connecting`, `Error`) → `OFF`; no pairing
         * (`null`, `Unpaired`) → `UNPAIRED`.
         */
        fun of(state: LinkState?): PhoneLinkStatus = when (state) {
            null, LinkState.Unpaired -> PhoneLinkStatus.UNPAIRED
            is LinkState.Connected -> PhoneLinkStatus.CONNECTED
            LinkState.Disconnected, LinkState.Connecting, is LinkState.Error -> PhoneLinkStatus.OFF
        }
    }
}
