package com.bydmate.app.agent.call

import android.net.Uri

/**
 * Starts a phone call for an already-resolved number.
 *
 * Implementations never branch on the car model or firmware: [CallStarterResolver] picks one by
 * capability only. Every outcome is explicit — there is no silent no-op, and a dial screen without
 * a placed call is [CallOutcome.NeedsUserTap], never [CallOutcome.Started].
 */
interface CallStarter {

    /**
     * Starts a call to [number]: the dialable form produced by `PhoneNumbers.dialString`
     * from the raw stored number (digits, `*` and `#`, a kept leading `+`, a leading `00` turned
     * into `+`; e.g. `+375291234567`, `0612345678` or `*123#`). It is never a matching key and
     * never a rewritten country code; it goes straight into the `tel:` URI.
     *
     * @return what actually happened: the call was placed, only a dial screen opened, or why
     *   nothing happened.
     */
    suspend fun start(number: String): CallOutcome
}

/** What starting a call actually did. */
sealed interface CallOutcome {

    /** The call was placed (or handed to the head unit's dialer with a dial keypress). */
    data object Started : CallOutcome

    /**
     * Only a dial screen opened; the driver still has to press the green button.
     * [dialUri] is the `tel:` URI shown, for logs that must not carry the number itself.
     */
    data class NeedsUserTap(val dialUri: String) : CallOutcome

    /** Nothing happened. [reason] is a stable machine tag, never a user-facing sentence. */
    data class Failed(val reason: String) : CallOutcome
}

/**
 * `tel:` URI for [number], the dial string produced by `PhoneNumbers.dialString`.
 *
 * Built as `Uri.parse("tel:" + Uri.encode(number, "+"))`: `Uri.parse("tel:$number")` alone would
 * treat a `#` in a dial code (`*123#`) as the URI fragment and cut it from the dialed number,
 * while `Uri.fromParts` would encode `+` as `%2B` and change the observable `dataString` from
 * `tel:+…`. The allow-list keeps `+` and digits literal; `#` becomes `%23`, which
 * `getSchemeSpecificPart()` decodes back to `#`.
 */
internal fun telUri(number: String): Uri = Uri.parse("tel:" + Uri.encode(number, "+"))
