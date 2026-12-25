package com.bydmate.app.assistant.ports

import com.bydmate.app.assistant.core.PhoneContentKind

/**
 * Clears the in-memory phone content of one [PhoneContentKind] when the driver switches that
 * phone capability off (D-1).
 *
 * Implemented over the link content holders (calendar cache, calendar snapshot, message inbox
 * and call state) and called synchronously by `PhoneContentAccess` before it publishes the new
 * permissions, so switching off takes effect at once and nothing stays held.
 */
fun interface PhoneContentEvictionPort {
    /** Drops everything held for [kind]; content for it must be fetched again after it is on. */
    fun clear(kind: PhoneContentKind)
}
