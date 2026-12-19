package com.bydmate.app.assistant.services

import kotlinx.coroutines.CancellationException

/**
 * Runs [block] like `runCatching`, but lets [CancellationException] unwind so coroutine
 * cancellation is never reported as a failure.
 *
 * Shared by the port services for leaf calls that throw: a failed leaf call becomes a typed port
 * failure instead of escaping the tool call.
 */
@Suppress("TooGenericExceptionCaught") // keeps runCatching's scope; device-only Errors must not escape the tool call
internal inline fun <T> safeCallCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }
