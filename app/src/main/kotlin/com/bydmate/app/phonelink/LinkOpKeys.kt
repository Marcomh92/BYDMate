package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.Base64Url
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkCrypto

/**
 * Write idempotency keys (`op_key`, LP.6).
 *
 * A key is 128 random bits as base64url without padding. Create one when the driver approves an
 * action, store it with the proposal and reuse it on every retry of that same action; keys must
 * never repeat, not even across app restarts.
 */
object LinkOpKeys {
    /** A new, never reused `op_key`. */
    fun newOpKey(): String = Base64Url.encode(LinkCrypto.randomBytes(Limits.OP_KEY_RANDOM_BYTES))
}
