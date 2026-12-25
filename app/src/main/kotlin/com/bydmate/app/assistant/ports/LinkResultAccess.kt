package com.bydmate.app.assistant.ports

import com.bydmate.app.phonelink.LinkResult as PhoneLinkResult

/**
 * Exhaustive accessors over [LinkResult] for assistant capabilities.
 *
 * The nested success and failure branches of the phone-link sealed result live in `phonelink`,
 * which capabilities do not import; these helpers keep branch handling type-safe through the
 * port layer.
 */

/** The value of a successful result, or null for a failure. */
fun <T> LinkResult<T>.valueOrNull(): T? = (this as? PhoneLinkResult.Ok<T>)?.value

/** The failure of a failed result, or null for a success. */
fun LinkResult<*>.failureOrNull(): LinkFailure? = (this as? PhoneLinkResult.Err)?.failure

/** True when a successful write's answer is the phone's replay of an earlier attempt (LP.6). */
val LinkResult<*>.isReplayed: Boolean
    get() = (this as? PhoneLinkResult.Ok<*>)?.replayed == true

/**
 * Maps a successful result's value with [onOk] or a failed result's failure with [onErr].
 *
 * Inline so callers can return early from either branch in the surrounding function.
 */
inline fun <T, R> LinkResult<T>.foldResult(
    onOk: (T) -> R,
    onErr: (LinkFailure) -> R,
): R = when (val result = this) {
    is PhoneLinkResult.Ok -> onOk(result.value)
    is PhoneLinkResult.Err -> onErr(result.failure)
}
